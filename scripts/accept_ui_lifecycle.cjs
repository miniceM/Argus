/**
 * 页面验收：RESUME / 重评不重调 / 发布门禁 三个新入口。
 *
 * 用系统 Chrome（Playwright 1.61）+ 真实点击，不走 API 捷径。
 * 截图输出到 task/smoke-assets/。
 *
 * 前置：三件套已在 5173/8090/8099 运行；已存在一个 CANCELLED launch（最新创建，列表第一行）。
 * 用法：node scripts/accept_ui_lifecycle.cjs
 */
const path = require("path");
const fs = require("fs");
const { chromium } = require(
  "/Users/yuyueren/.npm/_npx/e41f203b7505f1fb/node_modules/playwright",
);

const ROOT = path.resolve(__dirname, "..");
const OUT = path.join(ROOT, "task", "smoke-assets");
const BASE = "http://127.0.0.1:5173";

function stamp() {
  return new Date().toISOString().replace(/[:.]/g, "-");
}

async function waitNotice(page, needle, timeout = 25000) {
  await page.waitForFunction(
    (text) => {
      const el = document.querySelector(".alert.ok");
      return Boolean(el && el.textContent && el.textContent.includes(text));
    },
    needle,
    { timeout },
  );
  return (await page.locator(".alert.ok").textContent())?.trim();
}

async function main() {
  fs.mkdirSync(OUT, { recursive: true });
  const run = stamp();
  const results = [];
  const consoleErrors = [];

  const browser = await chromium.launch({
    executablePath: "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    headless: true,
    args: ["--no-sandbox", "--disable-dev-shm-usage"],
  });
  const page = await browser.newPage({ viewport: { width: 1480, height: 1200 } });
  page.on("console", (msg) => {
    if (msg.type() === "error") consoleErrors.push(msg.text());
  });
  page.on("pageerror", (err) => consoleErrors.push(String(err)));

  try {
    // 1) 列表页
    await page.goto(`${BASE}/launches`, { waitUntil: "networkidle" });
    await page.waitForSelector("tbody tr", { timeout: 15000 });
    await page.screenshot({
      path: path.join(OUT, `ui-${run}-01-launches.png`),
      fullPage: true,
    });

    // 2) 已完成的 v2 轮（pass）→ 详情 → 重评 → 发布门禁
    //    必须再过滤 COMPLETED：列表第一行是刚造的 CANCELLED，它没有「重评」按钮。
    //    再过滤「设为基线」：挑一个非基线轮，门禁才是"新版 vs 基线"（基线自己会被 SAME_AS_BASELINE 拦）。
    const v2Row = page
      .locator("tbody tr")
      .filter({ hasText: "jarvis-smoke:v2" })
      .filter({ hasText: "COMPLETED" })
      .filter({ hasText: "设为基线" })
      .first();
    await v2Row.getByRole("button", { name: "查看冻结" }).click();
    await page.waitForSelector("h2:has-text('冻结内容')", { timeout: 15000 });
    await page.waitForSelector("button:has-text('重评')", { timeout: 20000 });
    await page.waitForTimeout(400);
    await page.screenshot({
      path: path.join(OUT, `ui-${run}-02-detail.png`),
      fullPage: true,
    });

    const hasReevaluate = await page
      .getByRole("button", { name: "重评（不重调）" })
      .isVisible();
    results.push(`重评按钮可见: ${hasReevaluate}`);

    await page.getByRole("button", { name: "重评（不重调）" }).click();
    const reevaluateText = await waitNotice(page, "已重评");
    results.push(`重评结果: ${reevaluateText}`);
    await page.screenshot({
      path: path.join(OUT, `ui-${run}-03-reevaluate.png`),
      fullPage: true,
    });

    await page.getByRole("button", { name: "发布门禁" }).click();
    const gateText = await waitNotice(page, "发布门禁");
    results.push(`门禁结果: ${gateText}`);
    await page.screenshot({
      path: path.join(OUT, `ui-${run}-04-release-gate.png`),
      fullPage: true,
    });

    // 3) CANCELLED 轮（列表第一行）→ 继续执行
    await page.reload({ waitUntil: "networkidle" });
    await page.waitForSelector("tbody tr", { timeout: 15000 });
    const firstRow = page.locator("tbody tr").first();
    await firstRow.getByRole("button", { name: "查看冻结" }).click();
    await page.waitForSelector("h2:has-text('冻结内容')", { timeout: 15000 });

    const resumeButton = page.getByRole("button", { name: "继续执行" });
    const hasResume = await resumeButton.isVisible();
    results.push(`继续执行按钮可见: ${hasResume}`);
    if (hasResume) {
      await page.screenshot({
        path: path.join(OUT, `ui-${run}-05-resume-before.png`),
        fullPage: true,
      });
      await resumeButton.click();
      const resumeText = await waitNotice(page, "恢复到可执行状态");
      results.push(`继续执行结果: ${resumeText}`);
      await page.screenshot({
        path: path.join(OUT, `ui-${run}-06-resume-after.png`),
        fullPage: true,
      });
    }
  } finally {
    await browser.close();
  }

  const summary = {
    run,
    results,
    consoleErrors,
    screenshots: fs
      .readdirSync(OUT)
      .filter((name) => name.includes(run))
      .sort(),
  };
  console.log(JSON.stringify(summary, null, 2));
  if (consoleErrors.length > 0) {
    process.exitCode = 2;
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
