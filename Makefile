SHELL := /bin/bash
COMPOSE := docker compose --env-file .env.poc
ARGUS_BUILD_ID ?= $(shell git rev-parse HEAD)
S4_PYTHON ?= $(if $(wildcard .venv/bin/python),.venv/bin/python,python3)

.PHONY: validate validate-i18n build-langfuse-i18n validate-langfuse-integration up down logs bootstrap demo ps clean trajectory-prepare trajectory-test
validate:
	./scripts/validate.sh

# 准备阶段允许下载固定镜像/哈希锁定依赖；测试阶段只使用预装的本地制品。
trajectory-prepare:
	$(S4_PYTHON) -c 'import sys; assert sys.version_info[:2] == (3, 12), "S4 requires Python 3.12"'
	$(S4_PYTHON) -m venv tests/fixtures/trajectory_agents/.venv
	tests/fixtures/trajectory_agents/.venv/bin/python -m pip install --require-hashes -r tests/fixtures/trajectory_agents/requirements.txt
	$(S4_PYTHON) tests/fixtures/trajectory_agents/prepare.py

trajectory-test:
	$(S4_PYTHON) -m pytest -q tests/test_trajectory_backend_integration.py tests/test_trajectory_observation_integration.py -m trajectory_local

validate-i18n:
	./deploy/langfuse/scripts/validate-i18n.sh

build-langfuse-i18n:
	./deploy/langfuse/scripts/build-image.sh

validate-langfuse-integration:
	./deploy/langfuse/scripts/validate-integration.sh

up:
	ARGUS_BUILD_ID=$(ARGUS_BUILD_ID) $(COMPOSE) up -d --build

down:
	$(COMPOSE) down

logs:
	$(COMPOSE) logs -f --tail=200

ps:
	$(COMPOSE) ps

bootstrap:
	./scripts/bootstrap.sh

demo:
	./scripts/run-demo.sh

clean:
	$(COMPOSE) down -v --remove-orphans

console-dev:
	pnpm --dir services/console dev

console-build:
	pnpm --dir services/console build

console-test:
	pnpm --dir services/console test

# Playwright drives `vite preview`, which serves dist/. Without the build
# first, the suite silently tests the previous bundle.
console-e2e: console-build
	pnpm --dir services/console test:e2e

# ---- 重构阶段：Langfuse Bridge (A) 与 Java 控制面 (B) ----
# 两者独立于现有 Runner 门禁，互不影响；迁移完成后才并入主校验。

bridge-install:
	cd services/langfuse-bridge && python3 -m venv .venv && .venv/bin/pip install -q -r requirements-dev.txt

bridge-dev:
	cd services/langfuse-bridge && .venv/bin/uvicorn app.main:app --host 127.0.0.1 --port 8099 --reload

bridge-test:
	cd services/langfuse-bridge && .venv/bin/python -m pytest -q

java-test:
	cd services/argus-java && mvn -q test

java-run:
	cd services/argus-java && mvn -q spring-boot:run

web-install:
	cd services/argus-web && npm install

web-dev:
	cd services/argus-web && npm run dev

web-test:
	cd services/argus-web && npm run test

web-build:
	cd services/argus-web && npm run build

# 一键启动 A(bridge:8099) → B(java:8090) → 前端(vite:5173) 并做验收自检。
# 前台常驻，Ctrl-C 一键停三个进程；--check 自检后自动退出，便于 CI。
dev-all:
	python3 scripts/serve_all.py

dev-all-check:
	python3 scripts/serve_all.py --check

# Java Demo：调 LLM 并把 trace 经 Bridge 报到 Langfuse（业务侧零 Langfuse SDK）
# 默认离线 LLM（固定话术），保证没有模型 key 也能验证 trace 链路。
demo-java-build:
	cd services/argus-demo-java && mvn -q -DskipTests package

demo-java-run:
	cd services/argus-demo-java && DEMO_LLM_FAKE=$${DEMO_LLM_FAKE:-true} java -jar target/argus-demo-java-0.1.0.jar

# 闭环验证：对话 → 上报 → 经 Bridge 回读两个观测（需 demo 与 bridge 都在运行）
demo-java-check:
	services/langfuse-bridge/.venv/bin/python scripts/demo_java_check.py

# 真机 Langfuse 冒烟（读 .env.langfuse，只读、只输出掩码）
langfuse-smoke:
	python3 scripts/smoke_langfuse.py

# 真机 Langfuse：先建数据集，再跑端到端（bridge → java → 本地被测 Agent）
langfuse-dataset:
	services/langfuse-bridge/.venv/bin/python scripts/bootstrap_langfuse_dataset.py

e2e-langfuse:
	python3 scripts/e2e_langfuse.py

e2e-langfuse-fail:
	python3 scripts/e2e_langfuse.py --agent-mode broken --expect fail

# 跨实现结论对拍：Java 的冻结/执行结果 vs Python 真实判定模块（逐层比较）
parity-langfuse:
	python3 scripts/e2e_langfuse.py --dump /tmp/argus-parity-pass.json
	services/langfuse-bridge/.venv/bin/python scripts/parity_python_java.py /tmp/argus-parity-pass.json
	python3 scripts/e2e_langfuse.py --agent-mode mixed --expect fail --dump /tmp/argus-parity-mixed.json
	services/langfuse-bridge/.venv/bin/python scripts/parity_python_java.py /tmp/argus-parity-mixed.json

# 执行层对拍：两边的真实出站请求（映射 / traceparent / 重试 / 202 拒绝）
parity-execution:
	services/langfuse-bridge/.venv/bin/python scripts/parity_execution.py
