"""Browser regression for the Console's shipped assets, with deterministic session and API responses.

Run with Python 3.10+, playwright and a local Chrome installation:
    python src/test/ui/test_quota_overrides.py
Set UQP_BROWSER_CHANNEL=msedge to use Edge, or chromium for Playwright's Chromium.
"""
from datetime import datetime, timedelta, timezone
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
from threading import Thread
import unittest
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright


TENANTS = [{"id": "ops", "name": "运维组"}, {"id": "sales", "name": "销售部"}]
GROUP_LIMITS = (
    "maxConcurrency", "maxConcurrencyPerAccount",
    "trinoMaxConcurrency", "trinoMaxConcurrencyPerAccount",
    "sparkMaxConcurrency", "sparkMaxConcurrencyPerAccount",
    "dbMaxConcurrency", "dbMaxConcurrencyPerAccount",
    "cpu1dSec", "cpu7dSec", "spark1dSec", "spark7dSec",
)
GROUPS = [
    {"name": "sales-default", "tenant": "sales", "isDefault": True, "trinoMaxConcurrency": 12},
    {"name": "sales-rg", "tenant": "sales", "isDefault": False, "trinoMaxConcurrency": 6,
     "trinoMaxConcurrencyPerAccount": 2},
]
EXPIRES = (datetime.now(timezone.utc) + timedelta(hours=1)).isoformat()
OLD = {"id": 1, "resourceGroup": "sales-rg", "tenant": "sales", "account": None, "maxConcurrency": 8,
       "active": True, "expiresAt": EXPIRES}
EXTRA = {"id": 2, "resourceGroup": None, "tenant": "sales", "account": "alice", "engine": "spark",
         "extraConcurrency": 3, "active": True, "expiresAt": EXPIRES}
SHARED = {"id": 3, "resourceGroup": None, "tenant": "sales", "account": None, "engine": "trino",
          "extraConcurrency": 5, "active": True, "expiresAt": EXPIRES}


class Assets(SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class OverridesPageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        assets = Path(__file__).resolve().parents[2] / "main/resources"
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), partial(Assets, directory=str(assets)))
        Thread(target=httpd.serve_forever, daemon=True).start()
        cls.addClassCleanup(httpd.server_close)
        cls.addClassCleanup(httpd.shutdown)
        cls.origin = f"http://127.0.0.1:{httpd.server_port}"
        runtime = sync_playwright().start()
        cls.addClassCleanup(runtime.stop)
        cls.browser = runtime.chromium.launch(channel=os.getenv("UQP_BROWSER_CHANNEL", "chrome"))
        cls.addClassCleanup(cls.browser.close)

    def open(self, platform=True, non_admin=False, overrides=(OLD, EXTRA, SHARED)):
        page = self.browser.new_page(viewport={"width": 1440, "height": 960})
        self.addCleanup(page.close)
        self.writes = []
        visible_tenants = TENANTS if platform else TENANTS[1:]

        def respond(route):
            request = route.request
            url = urlsplit(request.url)
            path = url.path.removeprefix("/api/v1/")
            tenant = parse_qs(url.query).get("tenant", [None])[0]
            if request.method != "GET":
                self.writes.append((request.method, path, request.post_data_json if request.post_data else None))
                data = {"status": "ok"}
            elif path == "session":
                data = {"account": "admin", "platformAdmin": platform, "tenants": visible_tenants}
            elif non_admin:
                route.fulfill(status=403, json={"code": "NOT_ADMIN"})
                return
            elif path == "tenants":
                data = {"tenants": [dict(t, trinoQuota=12, sparkQuota=8) for t in visible_tenants]}
            elif path == "approvals":
                data = {"approvals": []}
            elif path == "resource-groups":
                data = {"resourceGroups": [g for g in GROUPS if tenant in (None, g["tenant"])]}
            elif path == "quota-overrides":
                data = {"overrides": [row for row in overrides if tenant in (None, row["tenant"])]}
            elif path == "changes":
                # Even overly permissive audit metadata must not enable tenant-wide rollback for tenant admins.
                data = {"entries": [{"id": i, "operator": "admin", "tenant": "sales", "targetType": "quota-override",
                                     "targetId": str(row["id"]), "action": action, "createdAt": EXPIRES, "restorable": True,
                                     "detail": {"before": row if action == "DELETE" else None,
                                                "after": row if action == "CREATE" else None}}
                                    for i, (row, action) in enumerate(((OLD, "CREATE"), (EXTRA, "DELETE"), (SHARED, "DELETE")), start=100)
                                    if tenant in (None, row["tenant"])]}
            else:
                route.fulfill(status=404)
                return
            route.fulfill(json=data)

        page.route("**/api/v1/**", respond)
        page.goto(self.origin + "/ui/#/overrides")
        if not non_admin:
            expect(page.get_by_role("table", name="临时提额")).to_be_visible()
        return page

    def open_platform_changes(self, page):
        page.get_by_role("link", name="审批与变更").click()
        page.get_by_role("tab", name="变更记录").click()
        expect(page.get_by_role("table", name="变更记录")).to_be_visible()

    def test_account_without_admin_access_has_no_actions(self):
        page = self.open(platform=False, non_admin=True)
        expect(page.get_by_role("heading", name="没有控制台管理权限")).to_be_visible()
        expect(page.get_by_role("button", name="新建临时提额")).to_have_count(0)
        self.assertEqual(self.writes, [])

    def test_platform_creation_validation_and_payload_for_each_engine(self):
        # The backend rejects overlapping grants for the same tenant, engine and account.
        page = self.open(overrides=(OLD,))
        for engine, account in (("trino", None), ("spark", "alice"), ("spark", None), ("trino", "alice")):
            with self.subTest(engine=engine, account=account):
                page.get_by_role("button", name="新建临时提额").click()
                panel = page.get_by_role("dialog")
                # A stale invalid resource-group value must neither block nor contaminate a tenant grant.
                panel.locator('[data-field="trinoMaxConcurrency"] input').fill("x")
                panel.get_by_role("radio", name="租户并发").check()
                expect(panel.get_by_label("资源组", exact=True)).to_be_hidden()
                panel.get_by_label("租户", exact=True).select_option("sales")
                panel.get_by_label("引擎", exact=True).select_option(engine)
                account_input = panel.get_by_label("账号", exact=True)
                expect(account_input).to_have_attribute("aria-required", "false")
                if engine == "spark":
                    expect(panel).to_contain_text("Spark 临时提额仅作登记")
                    expect(panel).to_contain_text("留空时登记为全租户共享")
                else:
                    expect(panel.get_by_text("选填。留空时全租户共享新增并发，填写后仅该账号能使用。")).to_be_visible()
                    expect(panel).not_to_contain_text("Spark 临时提额仅作登记")
                account_input.fill(account or "  ")
                extra = panel.get_by_label("增加的并发数", exact=True)
                expect(extra).to_have_attribute("aria-required", "true")
                extra.fill("0")
                panel.get_by_label("原因", exact=True).fill("月报")
                writes_before = len(self.writes)
                panel.get_by_role("button", name="保存", exact=True).click()
                expect(extra).to_have_attribute("aria-invalid", "true")
                expect(extra).to_have_accessible_description("不能小于 1。")
                expect(panel.get_by_text("不能小于 1。", exact=True)).to_be_visible()
                self.assertEqual(len(self.writes), writes_before)
                extra.fill("3")
                panel.get_by_role("button", name="保存", exact=True).click()
                expect(panel).to_have_count(0)
                self.assertEqual(self.writes[-1], ("POST", "quota-overrides", {
                    "tenant": "sales", "engine": engine, "account": account, "extraConcurrency": 3,
                    "ttlSeconds": 3600, "reason": "月报",
                }))
                page.get_by_role("button", name="关闭提示").click()
        self.assertEqual(len(self.writes), 4)

    def test_platform_early_end_and_restore(self):
        page = self.open()
        grant = page.get_by_role("row").filter(has_text="alice")
        expect(grant).to_contain_text("销售部")
        expect(grant).to_contain_text("增加 3 个专属并发")
        expect(grant).to_contain_text("Spark 临时提额仅作登记")
        grant.get_by_role("button").click()
        dialog = page.get_by_role("alertdialog")
        expect(dialog).to_contain_text("Spark")
        expect(dialog).to_contain_text("不改变 Workspace 的实际并发上限")
        dialog.get_by_role("button", name="提前结束", exact=True).click()
        expect(dialog).to_have_count(0)
        self.open_platform_changes(page)
        row = page.get_by_role("row").filter(has_text="alice")
        expect(row).to_contain_text("销售部 · Spark · 账号 alice")
        row.locator("summary").click()
        expect(row.get_by_text("增加的并发数", exact=True)).to_be_visible()
        expect(row.get_by_text("3 个", exact=True)).to_be_visible()
        row.get_by_role("button").click()
        dialog.get_by_role("button", name="确认回滚", exact=True).click()
        expect(dialog).to_have_count(0)
        self.assertEqual(self.writes, [("DELETE", "quota-overrides/2", None), ("POST", "changes/101/restore", None)])

    def test_shared_grant_filter_end_and_restore(self):
        page = self.open()
        tenant_filter = page.locator("#tenant-filter")
        tenant_filter.select_option("ops")
        expect(page.get_by_text("现在没有生效中的临时提额。")).to_be_visible()
        tenant_filter.select_option("sales")
        grant = page.get_by_role("row").filter(has_text="全租户共享")
        expect(grant).to_contain_text("Trino")
        expect(grant).to_contain_text("增加 5 个共享并发")
        expect(grant).not_to_contain_text("全组")
        expect(grant).not_to_contain_text("null")
        grant.get_by_role("button").click()
        dialog = page.get_by_role("alertdialog")
        expect(dialog).to_contain_text("销售部 · Trino · 全租户共享")
        expect(dialog).to_contain_text("5 个")
        dialog.get_by_role("button", name="提前结束", exact=True).click()
        self.open_platform_changes(page)
        row = page.get_by_role("row").filter(has_text="销售部 · Trino · 全租户共享")
        row.locator("summary").click()
        expect(row.get_by_text("适用账号", exact=True)).to_be_visible()
        expect(row.get_by_text("全租户共享", exact=True)).to_be_visible()
        row.get_by_role("button").click()
        expect(dialog).to_contain_text("销售部 · Trino · 全租户共享")
        dialog.get_by_role("button", name="确认回滚", exact=True).click()
        expect(dialog).to_have_count(0)
        self.assertEqual(self.writes, [("DELETE", "quota-overrides/3", None), ("POST", "changes/102/restore", None)])

    def test_tenant_admin_can_manage_resource_group_overrides_only(self):
        page = self.open(platform=False)
        extra_row = page.get_by_role("row").filter(has_text="租户并发")
        expect(extra_row).to_have_count(2)
        expect(extra_row.get_by_role("button")).to_have_count(0)
        for per_account in (False, True):
            page.get_by_role("button", name="新建临时提额").click()
            panel = page.get_by_role("dialog")
            expect(panel.get_by_role("radio", name="租户并发")).to_have_count(0)
            # Tenant admins may adjust a custom group's limits, never those of the default group.
            panel.get_by_label("资源组", exact=True).select_option("sales-rg")
            panel.locator('[data-field="trinoMaxConcurrencyPerAccount"] input').fill("6")
            panel.get_by_label("原因", exact=True).fill("回归")
            if per_account:
                panel.get_by_role("radio", name="一个账号").check()
                account = panel.get_by_label("账号", exact=True)
                expect(account).to_have_attribute("aria-required", "true")
                writes_before = len(self.writes)
                panel.get_by_role("button", name="保存", exact=True).click()
                expect(account).to_have_attribute("aria-invalid", "true")
                expect(account).to_have_accessible_description("请填写。")
                expect(panel.get_by_text("请填写。", exact=True)).to_be_visible()
                self.assertEqual(len(self.writes), writes_before)
                account.fill("bob")
            panel.get_by_role("button", name="保存", exact=True).click()
            expect(panel).to_have_count(0)
            body = dict.fromkeys(GROUP_LIMITS)
            body.update(trinoMaxConcurrencyPerAccount=6, ttlSeconds=3600, reason="回归", resourceGroup="sales-rg",
                        account="bob" if per_account else None)
            self.assertEqual(self.writes[-1], ("POST", "quota-overrides", body))
            page.get_by_role("button", name="关闭提示").click()
        self.assertEqual(len(self.writes), 2)
        page.get_by_role("row").filter(has_text="sales-rg").get_by_role("button").click()
        page.get_by_role("alertdialog").get_by_role("button", name="提前结束", exact=True).click()
        page.get_by_role("link", name="变更记录").click()
        old_row = page.get_by_role("row").filter(has_text="sales-rg")
        for audience in ("alice", "全租户共享"):
            restricted = page.get_by_role("row").filter(has_text=audience)
            expect(restricted).to_be_visible()
            expect(restricted.get_by_role("button")).to_have_count(0)
        old_row.get_by_role("button").click()
        dialog = page.get_by_role("alertdialog")
        dialog.get_by_role("button", name="确认回滚", exact=True).click()
        expect(dialog).to_have_count(0)
        self.assertEqual(self.writes[-2:], [("DELETE", "quota-overrides/1", None), ("POST", "changes/100/restore", None)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
