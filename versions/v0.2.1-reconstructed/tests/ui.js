const { chromium } = require("playwright");
(async () => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM || "/usr/bin/chromium",
    headless: true,
    args: ["--no-sandbox","--disable-gpu","--disable-software-rasterizer"],
  });
  try {
    const page = await browser.newPage({
      viewport: { width: 1440, height: 900 },
    });
    const errors = [];
    page.setDefaultTimeout(15000);
    page.on("pageerror", (e) => console.error(e.message));
    page.on("pageerror", (e) => errors.push(e.message));
    await page.goto("http://127.0.0.1:18766");
    await page.waitForSelector(".stat");
    await page.screenshot({ path: "/tmp/migration-home.png" });
    await page.getByRole("button", { name: "驱动管理", exact: true }).click();
    await page.locator("#driverFile").setInputFiles("lib/h2-2.2.224.jar");
    await page.locator("#trusted").check();
    await page.getByRole("button", { name: "上传", exact: true }).click();
    await page.getByText("h2-2.2.224.jar", { exact: true }).waitFor();
    await page.getByRole("button", { name: "数据源管理", exact: true }).click();
    await page.getByRole("button", { name: "新增数据源" }).click();
    await page.locator("#sname").fill("Oracle 模拟");
    await page.locator("#sdriver").selectOption({ label: "h2-2.2.224.jar" });
    await page
      .locator("summary")
      .filter({ hasText: "生成 Oracle 地址" })
      .click();
    await page.locator("#odbhost").fill("example.invalid");
    await page.locator("#odbname").fill("test");
    await page.getByRole("button", { name: "填入连接串" }).click();
    if (
      (await page.locator("#surl").inputValue()) !==
      "jdbc:oracle:thin:@//example.invalid:1521/test"
    )
      throw Error("JDBC");
    await page.locator("#surl").fill("jdbc:h2:mem:ui");
    await page.locator("#suser").fill("sa");
    await page.getByRole("button", { name: "保存", exact: true }).click();
    await page.getByText("Oracle 模拟", { exact: true }).waitFor();
    await page.getByRole("button", { name: "SQL 测试", exact: true }).click();
    await page.getByRole("button", { name: "新增手工用例" }).click();
    await page.locator("#cname").fill("查询示例");
    await page.locator("#cold").fill("SELECT 1");
    await page.locator("#cnew").fill("SELECT 1");
    await page.getByRole("button", { name: "预览最终 SQL" }).click();
    await page.locator("#preview pre").first().waitFor();
    await page.screenshot({ path: "/tmp/migration-case.png" });
    const click = (name) =>
      page.getByRole("button", { name, exact: true }).click();
    await click("保存用例");
    await page.locator(".leaf").first().waitFor();
    await click("全选筛选结果");
    await page.getByText("已选 1 条", { exact: true }).waitFor();
    await click("新增手工用例");
    const dialog = page.locator("dialog");
    await dialog.locator("#cname").fill("第二条");
    await dialog.locator("#cold").fill("SELECT 2");
    await dialog.locator("#cnew").fill("SELECT 3");
    await dialog.getByRole("button", { name: "预览最终 SQL" }).click();
    await dialog.locator("mark").first().waitFor();
    await dialog.getByRole("button", { name: "保存用例" }).click();
    await page.locator(".leaf").nth(1).waitFor();
    await click("MCP 工具");
    await page.getByText("本机 MCP 服务", { exact: true }).waitFor();
    if (errors.length) throw Error(errors.join(";"));
    console.log(
      "PASS: browser navigation, upload, source creation, testcase SQL preview, save, select all, MCP panel, second case, diff highlighting, JDBC URL",
    );
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e);
  process.exit(1);
});
