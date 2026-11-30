/**
 * 页面验收：Agent 级 Langfuse 绑定。
 *
 * 用系统 Chrome（Playwright 1.61）+ 真实点击。截图输出到 task/smoke-assets/。
 *
 * 覆盖：
 *   1) 注册表单新增的 Langfuse 四项可见；
 *   2) 带三项凭据注册 → 列表出现「已绑定」，notice 回显地址；
 *   3) 未绑定的 Agent 在「评测任务」页会被拦下（按钮禁用 + 黄色提示）。
 *
 * 前置：三件套已在 5173/8090/8099 运行。
 * 用法：node scripts/accept_ui_agent_binding.cjs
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

async function waitNotice(page, needle, timeout = 20000) {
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
  const page = await browser.newPage({ viewport: { width: 1440, height: 1200 } });
  page.on("console", (msg) => {
    if (msg.type() === "error") consoleErrors.push(msg.text());
  });

  try {
    const agentId = "ui-bind-" + Date.now().toString(36);

    // 1) 注册表单的 Langfuse 区块
    await page.goto(BASE + "/agents", { waitUntil: "networkidle" });
    await page.waitForSelector("h1:has-text('Agent 与版本')", { timeout: 15000 });
    const hasBindingSection = await page.locator("h3:has-text('Langfuse 绑定')").count();
    const fieldCount = await page
      .locator("#agent-lf-base, #agent-lf-pk, #agent-lf-sk, #agent-lf-project")
      .count();
    results.push({
      step: "注册表单包含 Langfuse 绑定区块",
      ok: hasBindingSection === 1 && fieldCount === 4,
      detail: `section=${hasBindingSection} fields=${fieldCount}`,
    });
    await page.screenshot({ path: path.join(OUT, `ui-${run}-01-agents-form.png`), fullPage: true });

    // 2) 带凭据注册：绑定时不访问 Langfuse，所以假值也能绑定成功
    await page.fill("#agent-id", agentId);
    await page.fill("#agent-name", "Bind Check " + agentId);
    await page.fill("#agent-lf-base", "https://lf-ui.example");
    await page.fill("#agent-lf-pk", "pk-ui-check");
    await page.fill("#agent-lf-sk", "sk-ui-check");
    await page.fill("#agent-lf-project", "proj-ui");
    await page.click("button:has-text('注册')");
    const noticeText = await waitNotice(page, "并绑定 Langfuse");
    const rowText = (await page.locator(`tr:has(td:text-is('${agentId}'))`).first().innerText()).replace(/\s+/g, " ");
    results.push({
      step: "带凭据注册 → 列表标记已绑定",
      ok: rowText.includes("已绑定") && rowText.includes("proj-ui"),
      detail: `notice=${noticeText} | row=${rowText}`,
    });
    await page.screenshot({ path: path.join(OUT, `ui-${run}-02-agents-bound.png`), fullPage: true });

    // 3) 选中后出现「Langfuse 绑定」卡片（可换绑/解绑）
    const cardTitle = await page.locator(`h2:has-text('Langfuse 绑定 · ${agentId}')`).count();
    const unbindBtn = await page.locator("button:has-text('解绑')").count();
    results.push({
      step: "选中 Agent 出现绑定卡片与解绑入口",
      ok: cardTitle >= 1 && unbindBtn >= 1,
      detail: `card=${cardTitle} unbind=${unbindBtn}`,
    });
    await page.screenshot({ path: path.join(OUT, `ui-${run}-03-agent-binding-card.png`), fullPage: true });

    // 4) 未绑定 Agent 在评测页被拦下
    await page.goto(BASE + "/launches", { waitUntil: "networkidle" });
    await page.waitForSelector("h1:has-text('评测任务')", { timeout: 15000 });
    await page.selectOption("#l-agent", "debug-probe");
    await page.waitForTimeout(600);
    const hint = await page.locator("p:has-text('还没绑定 Langfuse')").count();
    const disabled = await page.locator("button:has-text('创建并冻结')").isDisabled();
    results.push({
      step: "未绑定 Agent 禁止发起评测",
      ok: hint >= 1 && disabled,
      detail: `hint=${hint} disabled=${disabled}`,
    });
    await page.screenshot({ path: path.join(OUT, `ui-${run}-04-launch-blocked.png`), fullPage: true });
  } catch (cause) {
    results.push({ step: "执行异常", ok: false, detail: String(cause && cause.message ? cause.message : cause) });
    await page.screenshot({ path: path.join(OUT, `ui-${run}-99-error.png`), fullPage: true }).catch(() => {});
  } finally {
    await browser.close();
  }

  console.log("\n== 验收结果 ==");
  let allOk = true;
  for (const item of results) {
    if (!item.ok) allOk = false;
    console.log(`  [${item.ok ? "OK  " : "FAIL"}] ${item.step}`);
    console.log(`         ${item.detail}`);
  }
  if (consoleErrors.length > 0) {
    console.log("\n  控制台错误：");
    for (const line of consoleErrors.slice(0, 8)) console.log("    " + line);
  }
  console.log(`\n截图目录：${OUT}（前缀 ui-${run}）`);
  process.exit(allOk ? 0 : 1);
}

main();
