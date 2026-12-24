from reportlab.pdfgen import canvas
from reportlab.lib.pagesizes import A4
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.lib.colors import HexColor
from pathlib import Path
import sys
root=Path(__file__).resolve().parents[1]
pdfmetrics.registerFont(TTFont('Noto',str(root/'src/main/resources/fonts/NotoSansSC-Regular.ttf')))
out=sys.argv[1]
c=canvas.Canvas(out,pagesize=A4); W,H=A4
navy='#17334d'; blue='#24699f'; grey='#52667a'; light='#e8f0f8'
def tx(x,y,t,size=12,col=navy):
 c.setFont('Noto',size); c.setFillColor(HexColor(col)); c.drawString(x,y,t)
def para(t,y,size=11,indent=0):
 line='';width=W-96-indent
 for ch in t:
  if pdfmetrics.stringWidth(line+ch,'Noto',size)>width:
   tx(48+indent,y,line,size);y-=18;line=''
  line+=ch
 if line:tx(48+indent,y,line,size);y-=18
 return y-5
def heading(title,page,sub):
 c.setFillColor(HexColor(navy));c.rect(0,H-145,W,145,fill=1,stroke=0)
 tx(48,H-40,'DB MIGRATION TESTER   /   0.2.0',10,'#acd0f2')
 tx(48,H-82,title,25,'#ffffff');tx(48,H-112,sub,11,'#c8ddf0')
 c.setStrokeColor(HexColor('#d7e0e9'));c.line(48,55,W-48,55)
 tx(48,34,'数据库迁移回归测试平台 | 行内试用说明',9,grey);tx(W-78,34,str(page)+' / 5',9,grey)
 return H-177
def section(y,title,text):
 tx(48,y,title,14,blue)
 return para(text,y-24)-18
def end(y):
 assert y>44,y
 c.showPage()
c.setTitle('数据库迁移回归测试平台 0.2.0 | 使用说明')
y=heading('升级与启动',1,'Oracle 19c → GaussDB 集中式 A 模式    /    Windows 与 Linux    /    Java 8')
y=section(y,'01   保留原版和数据目录','先停止旧版 JAR。复制整个 migration-data 到新版工作目录，保留原目录和原 JAR 以便回退。新版自动备份旧 state.json，仅继承驱动、数据源及微服务。旧 SQL 用例、接口用例和历史结果留在备份中。不要只复制密钥或单个 JSON 文件。')
y=section(y,'02   从新版目录启动','将新版 JAR 放在复制出的 migration-data 旁边。打开命令行，切换到该目录，依次执行下列命令。看到监听地址后，保持窗口打开。')
for l in ['java -version','java -jar db-migration-tester-0.2.0.jar','http://127.0.0.1:8080']:
 c.setFillColor(HexColor(light));c.roundRect(48,y-12,W-96,27,5,fill=1,stroke=0);tx(60,y-3,l,11);y-=35
y=section(y,'03   验证连接','首次使用时，在驱动管理上传两个行内批准的 JDBC 驱动。新增数据源时可直接粘贴 URL，也可填写 Oracle 的主机、端口及服务名。若 DBA 提供的是 SID，切换为 SID。保存后分别测试连接，密码加密保存在本机。')
y=section(y,'04   启动排查与回退','若没有任何输出，Windows 下用 where java 查看路径，改用 JDK 的完整 java.exe 路径。端口冲突时在命令后加 --port=18080，浏览器也改对应端口。若需回退，先停止新版，再从旧目录启动原版。回退工具不会撤销数据库写入。')
end(y)
y=heading('从提交定位 SQL 变更',2,'建议先选择上次卡住的微服务，关闭深度分析，核对扫描结果。')
y=section(y,'01   核对微服务映射','在「项目与微服务」选择项目根目录，发现并勾选本地仓库，或手工添加。按微服务选择正确的 Oracle 源库及 GaussDB 目标库。多个源库可以映射到同一目标库。遇到 Schema 或 @DBLink 时需人工核对访问权限。')
y=section(y,'02   选择起点和终点','在「Git 变更分析」勾选一个或多个仓库，读取 Commit。单次改造选父提交和改造提交，多次改造选择开始前和结束后的版本。程序只读本地快照。配置文件会列在变更清单里。需要关联接口时再勾选深度分析。')
y=section(y,'03   观察进度','点击「扫描所选微服务」，可以切换到其他页面。任务中心显示当前文件、进度、已识别项数、耗时及最近日志。建立索引时总数可能尚未确定，涉及多个仓库时总数会更新。关闭浏览器不会终止后台任务。')
y=section(y,'04   取消与继续','点击「取消任务」，当前文件处理结束后停止。重启 JAR 后，回到同一个任务点「继续任务」。程序重建版本索引，跳过已完成文件的 SQL 分析。若重新发起一次扫描，会创建新任务。已标记未处理的文件需查日志或人工补充。')
y=section(y,'05   审核并导入','从「查看扫描结果」核对 SQL 清单。差异视图支持左右或上下对比、忽略空白和跳转。勾选后加入测试用例。Wrapper、Provider、非字面量注解或自研插件可能需要手工整理，不能只凭扫描数量判断覆盖率。')
end(y)
y=heading('生成参数并执行测试',3,'推荐顺序    /    先预览单条查询，再小批量查询，最后处理写操作。')
y=section(y,'01   参数从哪里来','在「参数配置」中可按全局、项目、微服务设置常用条件，后者优先。新一轮导入时可复用同一服务同一 SQL 的历史参数。进入「SQL 测试」筛选并勾选用例，点击「批量生成参数」。每条上限默认 3，可调至 1 至 10。')
y=section(y,'02   用真实数据验证','程序根据可识别的查询条件和 JOIN 从源库联合采样，再用同一组参数预查两库。可尝试动态分支。生成数量取决于实际数据和语句结构。预查未命中时查看验证记录，可交给行内 AI 辅助，或手工补充参数。INSERT 需人工提供新增值。')
y=section(y,'03   检查最终 SQL','选择具体用例，核对数据源、两边 SQL 与绑定参数。点击「预览最终 SQL」，确认动态条件已展开。手工填写后保存。复杂 SQL 可直接提供最终语句。JDBC 问号占位符可用 {"_args":[10]} 指定绑定顺序。')
y=section(y,'04   批量执行','可以全选当前页或全选筛选结果，注意核对已选数量。点击「批量执行」，默认仅查询。未就绪或未授权的用例会跳过。任务中心可查看进度，执行批次中断后不会自动重放，请核对记录再选需要执行的项。')
y=section(y,'05   写入与回滚','单条用例的真实写入默认勾选，另需确认本次增删改。需要回滚时先取消真实写入。批量也可选择写入后回滚。高风险写入需单条二次确认。两库依次提交，存在单边成功的风险。回滚不能保证撤销序列、外部调用等副作用。')
end(y)
y=heading('判读结果与分批导出',4,'执行结论与数据差异分开记录。通过只表示满足当前用例的验证条件。')
y=section(y,'01   单边查到数据','例如同一参数在 Oracle 命中 20 行，GaussDB 命中 0 行，原记录保留为「待确认」。反向单边命中同样处理。程序尝试寻找两边均能命中的其他参数。找到后单独复测，点击「查看替代参数复测」可跳转。复测成功不能解释原差异。')
y=section(y,'02   双边均有数据或均为空','两边均有数据且列结构兼容，即使行数或内容不同，也可以执行通过，另列差异。列结构不兼容需确认。双方均为空时保留待确认，建议补参。最多读取每侧 500 行，长字段也可能截断，部分验证只覆盖已读数据。')
y=section(y,'03   自动对齐','优先尝试 ID、带 _ID 或 _NO 等后缀的列，在已读行内检查非空及唯一性。可输入以逗号分开的组合键后重新对齐。无可靠键、列名或列顺序不匹配时分开展示。数值精度等归一化差异会提示。对齐只影响查看方式。')
y=section(y,'04   增删改验证','核对本次影响行数与写后查验结果。简单新增查新增值，修改查目标字段，删除确认目标记录已消失。零影响、行数不同和验证不充分均需检查。复杂逻辑可填自定义验证 SELECT 并人工确认。写操作不会自动换参重试。')
y=section(y,'05   只导出选中记录','在「结果与报告」筛选批次，修改自动生成的名称和备注。勾选本次需要的记录，选择 Excel、HTML、PDF 或 JSON。若要完整反映复测过程，请同时勾选原始记录和复测记录。HTML 和 JSON 可含明细数据，请在内网保管。')
end(y)
y=heading('行内 AI 接入与验收',5,'MCP 默认关闭。只用网页也能完成扫描、测试和导出。')
y=section(y,'01   接入本机客户端','打开「MCP 工具」，启用服务，点击「复制配置 JSON」。在本机行内 AI 的 MCP 配置中加入该项。客户端须支持 HTTP MCP、Authorization 请求头和本机地址。若仅支持 stdio 或旧版 SSE，无法直接接入。配置含令牌，切勿外传。')
y=section(y,'02   工具调用规则','页面内可修改分析指引与各工具说明。保存后重新连接客户端。AI 根据指令和工具描述选择调用方式，实际选择由行内客户端决定。可查看近期调用记录。无需另外安装 Skill。更换令牌后需同步更新客户端。')
y=section(y,'03   可直接试用的指令','“列出待补参的用例，结合当前项目中的 Mapper 和枚举生成草稿，验证两端是否命中。只执行已经验证的查询，把待确认记录和失败原因分别列出来。遇到增删改只登记申请，交给我在网页确认。”')
y=section(y,'04   安全边界','只使用可信代码、驱动及授权测试库，优先使用只读账号。MCP 仅限本机，不能直接执行增删改。网页没有账号隔离，共享部署仅适用受控网络。保护整个 migration-data，里面包含密钥、参数、查询结果及访问令牌。')
y=section(y,'05   首轮行内验收','本地已用 Java 8、双 H2 和临时 Git 仓库验证。请重点核对真实驱动、Oracle 19c 与 GaussDB A 模式的日期和类型、复杂 JOIN、动态 XML、断点续扫、回滚和 MCP 客户端兼容性。外部反馈仅提供脱敏信息。')
end(y)
c.save()
