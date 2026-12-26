import React from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

const { mockApi, mockUploadDriver } = vi.hoisted(() => ({
  mockApi: vi.fn(),
  mockUploadDriver: vi.fn(),
}));

vi.mock('../src/api/client', () => ({
  api: mockApi,
  uploadDriver: mockUploadDriver,
}));

import { ConfirmProvider } from '../src/components/ui';
import ModalDialog from '../src/components/ModalDialog';
import DriversPage from '../src/pages/DriversPage';
import SourcesPage from '../src/pages/SourcesPage';
import ReposPage from '../src/pages/ReposPage';
import ScanPage from '../src/pages/ScanPage';
import JobsPage from '../src/pages/JobsPage';
import CasesPage, { CaseEditor } from '../src/pages/CasesPage';
import PresetsPage from '../src/pages/PresetsPage';
import ApisPage, { ApiEditorForm } from '../src/pages/ApisPage';
import RunsPage from '../src/pages/RunsPage';
import McpPage from '../src/pages/McpPage';
import RunDetailModal from '../src/components/RunDetailModal';
import ResourceMonitorDrawer from '../src/components/ResourceMonitorDrawer';

const noopRunAction = async (_key, fn) => fn();

function renderWithConfirm(ui) {
  return render(<ConfirmProvider>{ui}</ConfirmProvider>);
}

beforeEach(() => {
  mockApi.mockReset();
  mockUploadDriver.mockReset();
});

describe('全量页面交互与组件升级测试', () => {
  it('DriversPage 支持弹窗上传、前端校验、无 SPI 错误恢复、筛选搜索与依赖删除分流', async () => {
    const user = userEvent.setup();
    const onRefresh = vi.fn().mockResolvedValue(undefined);
    const onDelete = vi.fn();
    const setNotice = vi.fn();
    const onNavigate = vi.fn();

    mockUploadDriver
      .mockRejectedValueOnce(new Error('请输入 JDBC Driver 类名'))
      .mockResolvedValueOnce({
        id: 'drv-new',
        name: 'mysql-connector.jar',
        class: 'com.mysql.cj.jdbc.Driver',
      });

    renderWithConfirm(
      <DriversPage
        drivers={[
          {
            id: 'builtin-oracle-ojdbc8',
            name: 'Oracle 内置驱动 (ojdbc8 19.24)',
            file: 'builtin:classpath',
            class: 'oracle.jdbc.OracleDriver',
          },
          {
            id: 'drv-used',
            name: 'custom-used.jar',
            file: 'drv-used.jar',
            class: 'com.example.UsedDriver',
            size: 2048000,
            createdAt: '2026-12-20T14:22:00Z',
          },
          {
            id: 'drv-free',
            name: 'custom-free.jar',
            file: 'drv-free.jar',
            class: 'com.example.FreeDriver',
            size: 1024000,
            createdAt: '2026-12-24T18:10:00Z',
          },
        ]}
        sources={[
          {
            id: 'src-1',
            name: 'Oracle-SIT-账务主库',
            role: 'source',
            driver: 'drv-used',
            url: 'jdbc:oracle:thin:@//10.0.0.1:1521/ORCL',
          },
        ]}
        busyKey=""
        setNotice={setNotice}
        onRefresh={onRefresh}
        onDelete={onDelete}
        onNavigate={onNavigate}
      />,
    );

    // 内置驱动展示只读标识而非删除按钮
    expect(screen.getByText('不可删')).toBeInTheDocument();

    // 分段筛选与关键词搜索
    await user.click(screen.getByRole('radio', { name: /自定义/ }));
    expect(screen.queryByText(/Oracle 内置驱动/)).not.toBeInTheDocument();
    expect(screen.getByText('custom-used.jar')).toBeInTheDocument();

    await user.type(document.getElementById('driverSearch'), 'FreeDriver');
    expect(screen.queryByText('custom-used.jar')).not.toBeInTheDocument();
    expect(screen.getByText('custom-free.jar')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '清空输入' }));
    await user.click(screen.getByRole('radio', { name: /全部/ }));

    // 关联数据源详情弹窗
    await user.click(screen.getByRole('button', { name: /1 个数据源/ }));
    expect(screen.getByText('驱动详情与引用关系')).toBeInTheDocument();
    expect(screen.getByText('Oracle-SIT-账务主库')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '关闭' }));

    // 删除被引用驱动 -> 弹出依赖拦截弹窗，不触发 onDelete
    const usedRow = screen.getByText('custom-used.jar').closest('tr');
    await user.click(within(usedRow).getByRole('button', { name: /删除/ }));
    expect(screen.getByText('无法删除：该驱动仍被数据源引用')).toBeInTheDocument();
    expect(onDelete).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: '我知道了' }));

    // 删除未引用驱动 -> 传递专属确认配置给 onDelete
    const freeRow = screen.getByText('custom-free.jar').closest('tr');
    await user.click(within(freeRow).getByRole('button', { name: /删除/ }));
    expect(onDelete).toHaveBeenCalledWith(
      'drivers',
      'drv-free',
      expect.objectContaining({
        title: '确认删除该自定义驱动？',
        targetText: expect.stringContaining('custom-free.jar'),
      }),
    );

    // 打开上传弹窗，测试非法文件客户端拦截
    await user.click(screen.getByRole('button', { name: /上传 JDBC 驱动/ }));
    const uploadBtn = screen.getByRole('button', { name: /上传并安装/ });
    expect(uploadBtn).toBeDisabled();

    const fileInput = document.getElementById('driverFile');
    const badFile = new File(['bad'], 'not-driver.zip', { type: 'application/zip' });
    fireEvent.change(fileInput, { target: { files: [badFile] } });
    expect(screen.getByText(/仅支持 \.jar 文件/)).toBeInTheDocument();
    expect(uploadBtn).toBeDisabled();

    // 选择合法 JAR -> 首次无 SPI 失败自动展开手动驱动类面板 -> 一键填入 MySQL 8 -> 上传成功
    const jarFile = new File(['jar-bytes'], 'mysql-connector.jar', {
      type: 'application/java-archive',
    });
    fireEvent.change(fileInput, { target: { files: [jarFile] } });
    expect(screen.getByText('mysql-connector.jar')).toBeInTheDocument();
    expect(uploadBtn).not.toBeDisabled();

    await user.click(uploadBtn);
    await waitFor(() => {
      expect(screen.getByText('请输入 JDBC Driver 类名')).toBeInTheDocument();
    });
    expect(document.getElementById('driverClass')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'MySQL 8' }));
    expect(document.getElementById('driverClass')).toHaveValue('com.mysql.cj.jdbc.Driver');

    await user.click(uploadBtn);
    await waitFor(() => {
      expect(mockUploadDriver).toHaveBeenLastCalledWith(
        jarFile,
        'com.mysql.cj.jdbc.Driver',
        expect.objectContaining({ onProgress: expect.any(Function) }),
      );
      expect(onRefresh).toHaveBeenCalledTimes(1);
      expect(setNotice).toHaveBeenCalledWith(
        expect.stringContaining('mysql-connector.jar'),
        'success',
      );
    });
  });

  it('SourcesPage 支持角色筛选搜索、智能驱动联动、多方言双向构建器、保存前测试、详情/诊断与删除依赖拦截', async () => {
    const user = userEvent.setup();
    const onSave = vi.fn().mockResolvedValue({ sources: [] });
    const onDelete = vi.fn();
    const setNotice = vi.fn();
    const onNavigate = vi.fn();

    mockApi.mockImplementation(async (endpoint, payload) => {
      if (endpoint === 'system/pools') {
        return {
          datasources: [
            {
              datasourceId: 'src-ora',
              initialized: true,
              activeConnections: 1,
              idleConnections: 2,
              totalConnections: 3,
              maxPoolSize: 8,
            },
          ],
        };
      }
      if (endpoint === 'system/pools/evict') {
        return { datasources: [] };
      }
      if (endpoint === 'testConnection') {
        if (payload?.id === 'src-gauss' && !payload?.url) {
          throw new Error('ORA-12514: TNS listener error');
        }
        return {
          message: '连接成功',
          product: payload?.url?.includes('opengauss') ? 'GaussDB' : 'Oracle',
          version: '19.24',
          latencyMs: 28,
        };
      }
      return {};
    });

    renderWithConfirm(
      <SourcesPage
        sources={[
          {
            id: 'src-ora',
            name: 'Oracle-SIT-账务主库',
            role: 'source',
            driver: 'builtin-oracle-ojdbc8',
            url: 'jdbc:oracle:thin:@//10.20.1.18:1521/ORCLPDB1',
            user: 'acct_ro',
            schema: 'ACCT_CORE',
          },
          {
            id: 'src-gauss',
            name: 'GaussDB-UAT-支付目标库',
            role: 'target',
            driver: 'builtin-opengauss-jdbc',
            url: 'jdbc:opengauss://10.20.9.40:26000/pay_db',
            user: 'pay_gauss',
            schema: '',
          },
        ]}
        drivers={[
          {
            id: 'builtin-oracle-ojdbc8',
            name: 'Oracle 内置驱动 (ojdbc8 19.24)',
            file: 'builtin:classpath',
            class: 'oracle.jdbc.OracleDriver',
          },
          {
            id: 'builtin-opengauss-jdbc',
            name: 'openGauss / GaussDB 内置驱动 (opengauss-jdbc 5.1.0)',
            file: 'builtin:classpath',
            class: 'org.opengauss.Driver',
          },
        ]}
        repos={[
          {
            id: 'repo-1',
            name: 'acct-service',
            project: '核心账务系统',
            source: 'src-ora',
            target: '',
          },
        ]}
        busyKey=""
        setNotice={setNotice}
        onSave={onSave}
        onDelete={onDelete}
        onNavigate={onNavigate}
      />,
    );

    // 分段筛选与关键词搜索
    await user.click(screen.getByRole('radio', { name: /GaussDB 目标/ }));
    expect(screen.queryByText('Oracle-SIT-账务主库')).not.toBeInTheDocument();
    expect(screen.getByText('GaussDB-UAT-支付目标库')).toBeInTheDocument();

    await user.click(screen.getByRole('radio', { name: /全部/ }));
    await user.type(document.getElementById('sourceSearch'), 'ORCLPDB1');
    expect(screen.getByText('Oracle-SIT-账务主库')).toBeInTheDocument();
    expect(screen.queryByText('GaussDB-UAT-支付目标库')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '清空输入' }));

    // 详情与引用关系弹窗
    await user.click(screen.getByRole('button', { name: /1 个微服务/ }));
    expect(screen.getByText('数据源详情与引用关系')).toBeInTheDocument();
    expect(screen.getByText('acct-service')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '关闭' }));

    // 删除被微服务引用的数据源 -> 弹出依赖拦截弹窗，不调用 onDelete
    const oraRow = screen.getByText('Oracle-SIT-账务主库').closest('tr');
    await user.click(within(oraRow).getByRole('button', { name: /删除/ }));
    expect(screen.getByText('无法删除：数据源正被引用')).toBeInTheDocument();
    expect(onDelete).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: '我知道了' }));

    // 删除未引用数据源 -> 传递包含名称与 URL 的确认配置
    const gaussRow = screen.getByText('GaussDB-UAT-支付目标库').closest('tr');
    await user.click(within(gaussRow).getByRole('button', { name: /删除/ }));
    expect(onDelete).toHaveBeenCalledWith(
      'sources',
      'src-gauss',
      expect.objectContaining({
        title: '确认删除该数据源？',
        targetText: expect.stringContaining('GaussDB-UAT-支付目标库'),
      }),
    );

    // 连接失败 -> 红色诊断胶囊 -> 打开连接失败诊断弹窗
    await user.click(within(gaussRow).getByRole('button', { name: /测试/ }));
    const diagBtn = await screen.findByRole('button', { name: /失败 · 诊断/ });
    await user.click(diagBtn);
    expect(screen.getByText('连接失败诊断')).toBeInTheDocument();
    expect(screen.getByText(/ORA-12514/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '关闭' }));

    // 新增弹窗：角色联动驱动、可视化连接串生成、密码显隐、保存前测试与提交
    await user.click(screen.getByRole('button', { name: /新增数据源/ }));
    await user.type(document.getElementById('sname'), 'Oracle-SIT-New');
    await user.click(screen.getByRole('radio', { name: 'Oracle / 源' }));
    expect(screen.getByText(/已根据「Oracle \/ 源」角色自动推荐驱动/)).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /可视化生成 \/ 解析 JDBC 连接串/ }));
    await user.type(document.getElementById('odbhost'), '10.0.0.8');
    await user.type(document.getElementById('odbname'), 'ORCL');
    await user.click(screen.getByRole('button', { name: /生成并填入 JDBC URL/ }));
    expect(document.getElementById('surl')).toHaveValue(
      'jdbc:oracle:thin:@//10.0.0.8:1521/ORCL',
    );

    const passInput = document.getElementById('spass');
    await user.type(passInput, 'Secret@1');
    expect(passInput).toHaveAttribute('type', 'password');
    await user.click(screen.getByRole('button', { name: '显示密码' }));
    expect(passInput).toHaveAttribute('type', 'text');

    // 保存前草稿测试连接
    await user.click(screen.getByRole('button', { name: /测试连接/ }));
    await waitFor(() => {
      expect(screen.getByText(/连接测试通过 · Oracle 19.24/)).toBeInTheDocument();
    });

    await user.click(screen.getByRole('button', { name: /保存数据源/ }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledWith(
        'sources',
        expect.objectContaining({
          name: 'Oracle-SIT-New',
          driver: 'builtin-oracle-ojdbc8',
          role: 'source',
          url: 'jdbc:oracle:thin:@//10.0.0.8:1521/ORCL',
          password: 'Secret@1',
        }),
      );
    });
  });

  it('SourcesPage 支持复制数据源预填与编辑态密码提示', async () => {
    const user = userEvent.setup();
    mockApi.mockResolvedValue({ datasources: [] });

    renderWithConfirm(
      <SourcesPage
        sources={[
          {
            id: 'src-ora',
            name: 'Oracle-SIT-账务主库',
            role: 'source',
            driver: 'builtin-oracle-ojdbc8',
            url: 'jdbc:oracle:thin:@//10.20.1.18:1521/ORCLPDB1',
            user: 'acct_ro',
            schema: 'ACCT_CORE',
          },
        ]}
        drivers={[
          {
            id: 'builtin-oracle-ojdbc8',
            name: 'Oracle 内置驱动 (ojdbc8 19.24)',
            file: 'builtin:classpath',
            class: 'oracle.jdbc.OracleDriver',
          },
        ]}
        repos={[]}
        busyKey=""
        setNotice={vi.fn()}
        onSave={vi.fn().mockResolvedValue({})}
        onDelete={vi.fn()}
        onNavigate={vi.fn()}
      />,
    );

    // 点击复制按钮 -> 预填名称 - 副本，密码不带加密存储徽标
    await user.click(screen.getByRole('button', { name: /复制数据源 Oracle-SIT-账务主库/ }));
    expect(screen.getByText(/复制数据源 · 基于 Oracle-SIT-账务主库/)).toBeInTheDocument();
    expect(document.getElementById('sname')).toHaveValue('Oracle-SIT-账务主库 - 副本');
    expect(screen.queryByText('已加密存储')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '取消' }));

    // 点击编辑按钮 -> 展示已加密存储徽标，展开连接串构建器自动反向解析 host/port/service
    await user.click(screen.getByRole('button', { name: /编辑/ }));
    expect(screen.getByText('已加密存储')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /可视化生成 \/ 解析 JDBC 连接串/ }));
    expect(document.getElementById('odbhost')).toHaveValue('10.20.1.18');
    expect(document.getElementById('odbport')).toHaveValue('1521');
    expect(document.getElementById('odbname')).toHaveValue('ORCLPDB1');
  });

  it('ReposPage 支持筛选搜索、目录扫描弹窗防重与统一预设导入、编辑路径校验与同库冲突拦截', async () => {
    const user = userEvent.setup();
    const onSave = vi.fn().mockResolvedValue({ repos: [] });
    const onDelete = vi.fn().mockResolvedValue(true);
    const setNotice = vi.fn();
    const onNavigate = vi.fn();
    const onOpenServiceCases = vi.fn();

    mockApi.mockImplementation(async (endpoint, payload) => {
      if (endpoint === 'discover') {
        return [
          { name: 'acct-core', path: '/opt/repos/acct-core' },
          { name: 'pay-settle', path: '/opt/repos/pay-settle' },
        ];
      }
      if (endpoint === 'branches') {
        return [
          { name: 'main', ref: 'refs/heads/main', type: 'branch', current: true },
          { name: 'release/2.0', ref: 'refs/heads/release/2.0', type: 'branch', current: false },
          { name: 'v2.0', ref: 'refs/tags/v2.0', type: 'tag', current: false },
        ];
      }
      return [];
    });

    function ReposHost() {
      const [root, setRoot] = React.useState('/opt/repos');
      const [disc, setDisc] = React.useState([]);
      return (
        <ConfirmProvider>
          <ReposPage
            repos={[
              {
                id: 'r-1',
                name: 'acct-core',
                project: '核心账务系统',
                path: '/opt/repos/acct-core',
                source: 'src-ora',
                target: 'src-gs',
              },
              {
                id: 'r-2',
                name: 'cust-svc',
                project: '客户中心',
                path: '/opt/repos/cust-svc',
                source: 'src-ora',
                target: '',
              },
            ]}
            sources={[
              {
                id: 'src-ora',
                name: 'Oracle-SIT',
                role: 'source',
                url: 'jdbc:oracle:thin:@//10.0.0.1:1521/ORCL',
              },
              {
                id: 'src-gs',
                name: 'GaussDB-UAT',
                role: 'target',
                url: 'jdbc:opengauss://10.0.0.2:26000/gauss',
              },
            ]}
            presets={[{ id: 'p-1', scope: 'repo:r-1', params: { a: 1 } }]}
            caseOptions={[
              { id: 'c-1', name: 'OrderMapper.select', service: 'acct-core' },
            ]}
            projectRoot={root}
            setProjectRoot={setRoot}
            discovered={disc}
            setDiscovered={setDisc}
            busyKey=""
            setNotice={setNotice}
            onSave={onSave}
            onDelete={onDelete}
            onNavigate={onNavigate}
            onOpenServiceCases={onOpenServiceCases}
          />
        </ConfirmProvider>
      );
    }

    render(<ReposHost />);

    // 状态分段筛选与关键词搜索
    await user.click(screen.getByRole('radio', { name: /待绑定/ }));
    expect(screen.queryByText('acct-core')).not.toBeInTheDocument();
    expect(screen.getByText('cust-svc')).toBeInTheDocument();
    await user.click(screen.getByRole('radio', { name: /全部/ }));

    await user.type(document.getElementById('repoSearch'), 'acct-core');
    expect(screen.getByText('acct-core')).toBeInTheDocument();
    expect(screen.queryByText('cust-svc')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '清空输入' }));

    // 详情弹窗：展示 Git 分支、关联资产并可跳转用例
    await user.click(screen.getByRole('button', { name: /1 用例 · 1 预设/ }));
    expect(screen.getByText('微服务详情与关联关系')).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByText(/路径有效 · 2 分支 \/ 1 标签/)).toBeInTheDocument();
    });
    await user.click(screen.getByRole('button', { name: /查看用例/ }));
    expect(onOpenServiceCases).toHaveBeenCalledWith('acct-core');

    // 打开扫描目录批量导入弹窗 -> 自动灰显已导入项、仅选中新仓库并应用统一预设
    await user.click(screen.getByRole('button', { name: /扫描目录导入/ }));
    await user.click(screen.getByRole('button', { name: /开始扫描/ }));
    await waitFor(() => {
      expect(screen.getByText('pay-settle')).toBeInTheDocument();
    });
    const existCheckbox = document.getElementById('discover-repo-0');
    const newCheckbox = document.getElementById('discover-repo-1');
    expect(existCheckbox).toBeDisabled();
    expect(newCheckbox).toHaveAttribute('data-state', 'checked');

    await user.clear(document.getElementById('disc-preset-project'));
    await user.type(document.getElementById('disc-preset-project'), '支付清算平台');
    await user.click(screen.getByRole('button', { name: /导入所选 \(1\)/ }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledWith(
        'repos',
        expect.objectContaining({
          name: 'pay-settle',
          path: '/opt/repos/pay-settle',
          project: '支付清算平台',
        }),
      );
    });

    // 手动添加弹窗：路径引号清洗 + 路径校验自动回填名称 + 一键填入双库 + 保存
    onSave.mockClear();
    await user.click(screen.getByRole('button', { name: /手动添加/ }));
    await user.type(document.getElementById('rpath'), '"/opt/repos/billing-api"');
    await user.click(screen.getByRole('button', { name: /校验仓库路径/ }));
    await waitFor(() => {
      expect(screen.getByText(/有效 Git 仓库/)).toBeInTheDocument();
    });
    expect(document.getElementById('rpath')).toHaveValue('/opt/repos/billing-api');
    expect(document.getElementById('rname')).toHaveValue('billing-api');

    await user.click(screen.getByRole('button', { name: '一键填入' }));
    await user.click(screen.getByRole('button', { name: '添加微服务' }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledWith(
        'repos',
        expect.objectContaining({
          name: 'billing-api',
          path: '/opt/repos/billing-api',
          source: 'src-ora',
          target: 'src-gs',
        }),
      );
    });

    // 删除传递安全说明与影响统计
    const acctRow = screen.getByText('acct-core').closest('tr');
    await user.click(within(acctRow).getByRole('button', { name: /删除/ }));
    expect(onDelete).toHaveBeenCalledWith(
      'repos',
      'r-1',
      expect.objectContaining({
        title: '确认移除该微服务？',
        safetyNotice: expect.stringContaining('不会删除磁盘上的本地 Git 仓库代码文件'),
        description: expect.stringContaining('1 条 SQL 测试用例'),
      }),
    );
  });

  it('CaseEditor 使用 SwitchCard、TagInput 与自定义 ConfirmDialog 放弃修改（无 window.confirm）', async () => {
    const user = userEvent.setup();
    const windowConfirmSpy = vi.spyOn(window, 'confirm');
    const onDiscardDraft = vi.fn();
    const onDraftChange = vi.fn();

    const sampleCase = {
      id: 'c-1',
      name: 'OrderMapper.selectPage',
      source: 'src-ora',
      target: 'src-gs',
      oldScript: 'SELECT * FROM t_order WHERE ROWNUM <= 10',
      newScript: 'SELECT * FROM t_order LIMIT 10',
      params: { id: 1 },
      emptyStringAsNull: false,
      ignoreMidnightTime: false,
      ignoreColumns: 'ROWNUM',
      numericTolerance: '',
      status: '参数已就绪',
    };

    renderWithConfirm(
      <CaseEditor
        caseItem={sampleCase}
        sources={[
          { id: 'src-ora', name: 'Oracle-SIT', role: 'source', url: 'jdbc:oracle:thin:@//a:1521/orcl' },
          { id: 'src-gs', name: 'GaussDB-SIT', role: 'target', url: 'jdbc:opengauss://b:15400/db' },
        ]}
        apis={[]}
        lastRun={null}
        cap={3}
        draft={{
          name: 'OrderMapper.selectPage-edited',
          source: 'src-ora',
          target: 'src-gs',
          oldScript: sampleCase.oldScript,
          newScript: sampleCase.newScript,
          paramsText: '{"id":1}',
          keys: '',
          oldVerify: '',
          newVerify: '',
          emptyStringAsNull: false,
          ignoreMidnightTime: false,
          ignoreColumns: 'ROWNUM',
          numericTolerance: '',
        }}
        busyKey=""
        runAction={noopRunAction}
        setNotice={vi.fn()}
        onDraftChange={onDraftChange}
        onDiscardDraft={onDiscardDraft}
        onSaveCase={vi.fn()}
        onDeleteCase={vi.fn()}
        onShowSqlDiff={vi.fn()}
        onOpenRun={vi.fn()}
        onLinkApi={vi.fn()}
        onEditApi={vi.fn()}
        onAfterRun={vi.fn()}
      />,
    );

    // 真实写入默认关闭，点击开启展示红色警示
    const commitSwitch = document.getElementById('commit');
    expect(commitSwitch).toHaveAttribute('data-state', 'unchecked');
    await user.click(commitSwitch);
    expect(commitSwitch).toHaveAttribute('data-state', 'checked');
    expect(screen.getByText(/已开启真实写入/)).toBeInTheDocument();

    // 展开高级比对选项并添加忽略列标签
    await user.click(screen.getByRole('button', { name: /高级比对选项/ }));
    const ignoreInput = document.getElementById('ignoreColumns');
    await user.type(ignoreInput, 'UPDATE_TIME{enter}');
    expect(onDraftChange).toHaveBeenCalledWith(
      'c-1',
      expect.objectContaining({ ignoreColumns: 'ROWNUM, UPDATE_TIME' }),
    );

    // 点击「放弃修改」弹出自定义 ConfirmDialog 而非 window.confirm
    await user.click(screen.getByRole('button', { name: /放弃修改/ }));
    expect(windowConfirmSpy).not.toHaveBeenCalled();
    expect(screen.getByText('确认放弃未保存的修改？')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '放弃修改' }));
    expect(onDiscardDraft).toHaveBeenCalledWith('c-1');
    windowConfirmSpy.mockRestore();
  });

  it('CasesPage 批量执行弹窗使用 RadioCards 并在真实提交前弹出危险 ConfirmDialog', async () => {
    const user = userEvent.setup();
    const windowConfirmSpy = vi.spyOn(window, 'confirm');
    const onLaunch = vi.fn().mockResolvedValue(undefined);
    let modalContent = null;

    function Host() {
      const [content, setContent] = React.useState(null);
      modalContent = setContent;
      return (
        <ConfirmProvider>
          <CasesPage
            casesPageData={{
              total: 1,
              offset: 0,
              limit: 50,
              hasMore: false,
              items: [
                {
                  id: 'c-dml',
                  name: 'OrderMapper.updateAmt',
                  service: 'acct-core',
                  oldScript: 'UPDATE t_order SET amt = 1 WHERE id = 1',
                  newScript: 'UPDATE t_order SET amt = 1 WHERE id = 1',
                  params: {},
                  status: '参数已就绪',
                },
              ],
            }}
            casesLoading={false}
            pinnedCase={null}
            services={['acct-core']}
            sources={[]}
            apis={[]}
            latestRunMap={new Map()}
            selectedId="c-dml"
            setSelectedId={vi.fn()}
            selectedIds={new Set(['c-dml'])}
            setSelectedIds={vi.fn()}
            caseSearch=""
            setCaseSearch={vi.fn()}
            caseService=""
            setCaseService={vi.fn()}
            caseFilter=""
            setCaseFilter={vi.fn()}
            casePage={0}
            setCasePage={vi.fn()}
            cap={3}
            setCap={vi.fn()}
            drafts={new Map()}
            busyKey=""
            runAction={noopRunAction}
            setNotice={vi.fn()}
            onLoadCasesPage={vi.fn()}
            onDraftChange={vi.fn()}
            onDiscardDraft={vi.fn()}
            onSaveCase={vi.fn()}
            onDeleteCase={vi.fn()}
            onOpenNewCaseModal={vi.fn()}
            onShowSqlDiff={vi.fn()}
            onOpenRun={vi.fn()}
            onLinkApi={vi.fn()}
            onEditApi={vi.fn()}
            onAfterRun={vi.fn()}
            onLaunch={onLaunch}
            openModal={(node) => setContent(node)}
          />
          <ModalDialog open={Boolean(content)} error="" onClose={() => setContent(null)}>
            {content}
          </ModalDialog>
        </ConfirmProvider>
      );
    }

    render(<Host />);
    await user.click(screen.getByRole('button', { name: /批量执行/ }));
    expect(screen.getByText(/执行 1 个用例/)).toBeInTheDocument();

    await user.click(screen.getByRole('radio', { name: /查询 \+ 真实提交/ }));
    await user.click(screen.getByRole('button', { name: /确认执行/ }));

    expect(windowConfirmSpy).not.toHaveBeenCalled();
    expect(screen.getByText('确认向双库提交真实变更？')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '确认提交' }));

    await waitFor(() => {
      expect(onLaunch).toHaveBeenCalledWith(
        expect.objectContaining({
          type: '执行',
          ids: ['c-dml'],
          commit: true,
          confirmWrite: true,
        }),
      );
    });
    expect(modalContent).toBeTruthy();
    windowConfirmSpy.mockRestore();
  });

  it('ScanPage、PresetsPage、ApisPage、McpPage 关键表单与开关交互正常', async () => {
    const user = userEvent.setup();
    const setScanDeep = vi.fn();

    const { unmount } = renderWithConfirm(
      <ScanPage
        repos={[{ id: 'r1', name: 'acct-core', path: '/opt/acct-core' }]}
        tasks={[]}
        scanLists={{
          r1: [
            { id: 'aaaa1111bbbb', parent: '00001111cccc', message: 'feat: 分页改造', parents: 1 },
          ],
        }}
        setScanLists={vi.fn()}
        scanBranches={{
          r1: [
            { ref: 'main', label: 'main（当前）', current: true, type: 'branch' },
            { ref: 'v1.0', label: '[Tag] v1.0', current: false, type: 'tag' },
          ],
        }}
        setScanBranches={vi.fn()}
        scanSettings={{ r1: { checked: true, ref: 'main', before: '00001111cccc', after: 'aaaa1111bbbb' } }}
        setScanSettings={vi.fn()}
        scanDeep={false}
        setScanDeep={setScanDeep}
        scanResult={[{ id: 'sc1', name: 'OrderMapper.select', status: '变更' }]}
        setScanResult={vi.fn()}
        scanChanges={[]}
        setScanChanges={vi.fn()}
        busyKey=""
        runAction={noopRunAction}
        onLaunch={vi.fn()}
        onImportCases={vi.fn()}
        onPreviewScan={vi.fn()}
        onJobLogs={vi.fn()}
        onJobStop={vi.fn()}
        onJobResume={vi.fn()}
        onJobDelete={vi.fn()}
        onJobResults={vi.fn()}
        onShowBatch={vi.fn()}
        onNavigate={vi.fn()}
      />,
    );

    await user.click(document.getElementById('deep'));
    expect(setScanDeep).toHaveBeenCalledWith(true);
    unmount();

    // PresetsPage grouped Select
    const onSavePreset = vi.fn().mockResolvedValue(undefined);
    const { unmount: unmountPreset } = renderWithConfirm(
      <PresetsPage
        repos={[{ id: 'r1', name: 'acct-core', project: 'bank' }]}
        presets={[]}
        busyKey=""
        runAction={noopRunAction}
        onSave={onSavePreset}
        onDelete={vi.fn()}
      />,
    );
    await user.click(document.getElementById('scope'));
    await user.click(screen.getByRole('option', { name: /^全局/ }));
    await user.click(screen.getByRole('button', { name: /保存配置/ }));
    await waitFor(() => {
      expect(onSavePreset).toHaveBeenCalledWith('presets', {
        id: '',
        scope: 'global',
        params: {},
      });
    });
    unmountPreset();

    // ApiEditorForm TagInput + HTTP Method Select
    const onSaveApi = vi.fn(async (build) => build());
    const { unmount: unmountApi } = renderWithConfirm(
      <ApiEditorForm
        apiItem={{ method: 'GET', path: '/api/orders', oracleBase: 'http://ora:8080' }}
        caseOptions={[]}
        onSave={onSaveApi}
        onRun={vi.fn()}
      />,
    );
    await user.type(document.getElementById('aignore'), 'data.traceId{enter}');
    await user.click(screen.getByRole('button', { name: /保存/ }));
    await waitFor(() => {
      expect(onSaveApi).toHaveBeenCalledTimes(1);
    });
    unmountApi();

    // McpPage SwitchCard + NumberStepper
    const onEditMcp = vi.fn().mockResolvedValue(undefined);
    renderWithConfirm(
      <McpPage
        mcp={{
          enabled: true,
          compactCatalog: true,
          maxResponseChars: 12000,
          guide: 'test guide',
          rules: { list_services: 'list all' },
          audit: [],
        }}
        busyKey=""
        runAction={noopRunAction}
        setNotice={vi.fn()}
        onEditMcp={onEditMcp}
      />,
    );
    await user.click(document.getElementById('mcp-compact-catalog'));
    await user.click(screen.getByRole('button', { name: /保存 MCP 配置与规则/ }));
    await waitFor(() => {
      expect(onEditMcp).toHaveBeenCalledWith(
        expect.objectContaining({ compactCatalog: false, maxResponseChars: 12000 }),
      );
    });
  });

  it('RunsPage 清理弹窗使用自定义 ConfirmDialog，RunDetailModal 与 ResourceMonitorDrawer 替换原生确认', async () => {
    const user = userEvent.setup();
    const windowConfirmSpy = vi.spyOn(window, 'confirm');
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'cleanup') return { removed: 5, message: '已清理 5 条' };
      if (endpoint === 'system/pools') {
        return {
          system: { heapPct: 20, heapUsedMb: 120, heapMaxMb: 512, javaVersion: '1.8', processors: 8, threadCount: 24, uptimeSec: 90 },
          summary: { poolCount: 2, activeConnections: 0, idleConnections: 2, totalConnections: 2, maxPoolSize: 36, threadsAwaitingConnection: 0, dynamicPoolCount: 1, configuredDatasourceCount: 1 },
          controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
          datasources: [
            { datasourceId: 'ds-1', name: 'Oracle-SIT', role: 'source', dbType: 'Oracle', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 16 },
          ],
        };
      }
      if (endpoint === 'system/pools/evict') {
        return {
          system: { heapPct: 20, heapUsedMb: 120, heapMaxMb: 512, javaVersion: '1.8', processors: 8, threadCount: 24, uptimeSec: 91 },
          summary: { poolCount: 1, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20, threadsAwaitingConnection: 0, dynamicPoolCount: 0, configuredDatasourceCount: 1 },
          controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
          datasources: [
            { datasourceId: 'ds-1', name: 'Oracle-SIT', role: 'source', dbType: 'Oracle', initialized: false, activeConnections: 0, idleConnections: 0, totalConnections: 0, maxPoolSize: 16 },
          ],
        };
      }
      return {};
    });

    function RunsHost() {
      const [modalNode, setModalNode] = React.useState(null);
      return (
        <ConfirmProvider>
          <RunsPage
            runsPageData={{ total: 0, offset: 0, limit: 25, hasMore: false, items: [] }}
            runsLoading={false}
            batches={[]}
            caseOptions={[]}
            runFilter=""
            setRunFilter={vi.fn()}
            runSearch=""
            setRunSearch={vi.fn()}
            runPage={0}
            setRunPage={vi.fn()}
            runIds={new Set()}
            setRunIds={vi.fn()}
            busyKey=""
            runAction={noopRunAction}
            setNotice={vi.fn()}
            onOpenRun={vi.fn()}
            onOpenCase={vi.fn()}
            onUpdateMeta={vi.fn()}
            onLoadRunsPage={vi.fn()}
            onRefresh={vi.fn()}
            openModal={(n) => setModalNode(n)}
            closeModal={() => setModalNode(null)}
          />
          <ModalDialog open={Boolean(modalNode)} error="" onClose={() => setModalNode(null)}>
            {modalNode}
          </ModalDialog>
        </ConfirmProvider>
      );
    }

    const { unmount } = render(<RunsHost />);
    await user.click(screen.getByRole('button', { name: /清理旧记录/ }));
    await user.click(screen.getByRole('button', { name: /确认清理/ }));
    expect(windowConfirmSpy).not.toHaveBeenCalled();
    expect(screen.getByText('确认清理旧执行记录？')).toBeInTheDocument();
    const alertDialog = screen.getByRole('alertdialog');
    await user.click(within(alertDialog).getByRole('button', { name: '确认清理' }));
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith(
        'cleanup',
        expect.objectContaining({ days: 30, keep: 100 }),
      );
    });
    unmount();

    // RunDetailModal collapsible + checkbox
    const { unmount: unmountDetail } = renderWithConfirm(
      <RunDetailModal
        run={{
          id: 'run-1',
          name: 'OrderMapper.selectPage',
          status: '测试通过',
          oracle: { columns: [{ name: 'ID' }], rows: [[1]], count: 1, ms: 5 },
          gauss: { columns: [{ name: 'ID' }], rows: [[1]], count: 1, ms: 4 },
          alignment: { keys: 'ID', diffs: 0, pairs: [{ a: 0, b: 0, fields: [] }] },
        }}
        onOpenRun={vi.fn()}
        onError={vi.fn()}
      />,
    );
    expect(document.getElementById('onlyRows')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /完整技术记录/ }));
    expect(screen.getByText(/"OrderMapper.selectPage"/)).toBeInTheDocument();
    unmountDetail();

    // ResourceMonitorDrawer eviction confirm
    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );
    await waitFor(() => {
      expect(screen.getByText('Oracle-SIT')).toBeInTheDocument();
    });
    await user.click(screen.getByRole('button', { name: /释放/ }));
    expect(windowConfirmSpy).not.toHaveBeenCalled();
    expect(screen.getByText(/确认释放「Oracle-SIT」连接池？/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '确认释放' }));
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('system/pools/evict', { id: 'ds-1' });
    });

    windowConfirmSpy.mockRestore();
  });

  it('McpPage 支持内网 HTTP 剪贴板降级、NumberStepper 键盘输入 25000、恢复默认确认弹窗与保存提示', async () => {
    const user = userEvent.setup();
    const onEditMcp = vi.fn().mockResolvedValue(undefined);
    const setNotice = vi.fn();

    const origClipboardDescriptor = Object.getOwnPropertyDescriptor(
      navigator,
      'clipboard',
    );
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: undefined,
    });
    const origExecCommand = document.execCommand;
    document.execCommand = vi.fn().mockReturnValue(true);

    try {
      renderWithConfirm(
        <McpPage
          mcp={{
            enabled: true,
            compactCatalog: true,
            maxResponseChars: 12000,
            guide: 'custom guide',
            rules: { list_services: 'custom rule' },
            audit: [],
          }}
          busyKey=""
          runAction={noopRunAction}
          setNotice={setNotice}
          onEditMcp={onEditMcp}
        />,
      );

      // 内网 HTTP（navigator.clipboard === undefined）降级复制成功并提示
      await user.click(screen.getByRole('button', { name: /复制配置 JSON/ }));
      await waitFor(() => {
        expect(document.execCommand).toHaveBeenCalledWith('copy');
        expect(setNotice).toHaveBeenCalledWith(
          expect.stringContaining('已复制 MCP 直连配置 JSON'),
          'success',
        );
      });

      // NumberStepper 支持直接键入 25000（不再被 min=2000 首位截断）
      const budgetInput = document.getElementById('mcp-budget');
      await user.clear(budgetInput);
      await user.type(budgetInput, '25000');
      expect(budgetInput).toHaveValue('25000');

      await user.click(screen.getByRole('button', { name: /保存 MCP 配置与规则/ }));
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith(
          expect.objectContaining({ maxResponseChars: 25000 }),
        );
        expect(setNotice).toHaveBeenCalledWith('MCP 配置与规则已保存', 'success');
      });

      // 恢复默认描述先弹出确认框，确认后才执行 reset 并发出成功提示
      await user.click(screen.getByRole('button', { name: /恢复默认描述/ }));
      expect(onEditMcp).not.toHaveBeenCalledWith({ reset: true });
      expect(screen.getByText('确认恢复默认工具描述？')).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: '确认恢复' }));
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith({ reset: true });
        expect(setNotice).toHaveBeenCalledWith(
          expect.stringContaining('已恢复默认 MCP 工具描述'),
          'success',
        );
      });
    } finally {
      document.execCommand = origExecCommand;
      if (origClipboardDescriptor) {
        Object.defineProperty(navigator, 'clipboard', origClipboardDescriptor);
      } else {
        delete navigator.clipboard;
      }
    }
  });

  it('ApisPage 批量执行全通过时使用 success 语义而非误报红卡，ApiEditorForm 规范化 method 并校验 caseId 脏状态', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();
    const onRefresh = vi.fn().mockResolvedValue(undefined);
    mockApi.mockResolvedValueOnce({
      total: 2,
      passed: 2,
      diff: 0,
      failed: 0,
    });

    const { unmount } = renderWithConfirm(
      <ApisPage
        apis={[
          { id: 'api-1', name: '查询订单', method: 'GET', path: '/api/orders/1', caseId: 'c-1' },
          { id: 'api-2', name: '查询账单', method: 'GET', path: '/api/bills/1', caseId: '' },
        ]}
        caseOptions={[{ id: 'c-1', name: 'OrderMapper.selectById' }]}
        busyKey=""
        runAction={noopRunAction}
        setNotice={setNotice}
        onRefresh={onRefresh}
        onEditApi={vi.fn()}
        onOpenCase={vi.fn()}
        onDelete={vi.fn()}
      />,
    );

    await user.click(screen.getByRole('button', { name: '全选' }));
    await user.click(screen.getByRole('button', { name: /批量执行已选接口（2）/ }));

    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith(
        'apiBatchRun',
        expect.objectContaining({ ids: ['api-1', 'api-2'] }),
      );
      expect(setNotice).toHaveBeenCalledWith(
        expect.stringContaining('失败 0'),
        'success',
      );
    });
    unmount();

    // ApiEditorForm: 小写 method 规范化为大写 + 修改关联 SQL 触发脏检查拦截
    const onRun = vi.fn(async (_side, execFn) => execFn());
    renderWithConfirm(
      <ApiEditorForm
        apiItem={{
          id: 'api-1',
          name: '查询订单',
          method: 'get',
          path: '/api/orders/1',
          caseId: '',
          oracleBase: 'http://ora:8080',
          gaussBase: 'http://gs:8080',
          headers: {},
        }}
        caseOptions={[{ id: 'c-1', name: 'OrderMapper.selectById' }]}
        onSave={vi.fn()}
        onRun={onRun}
      />,
    );

    expect(document.getElementById('amethod')).toHaveTextContent('GET');
    await user.click(document.getElementById('acase'));
    await user.click(screen.getByRole('option', { name: /OrderMapper\.selectById/ }));
    await expect(
      (async () => {
        let caught = null;
        onRun.mockImplementationOnce(async (_side, execFn) => {
          try {
            await execFn();
          } catch (err) {
            caught = err;
          }
        });
        await user.click(screen.getByRole('button', { name: /执行两端/ }));
        if (caught) throw caught;
      })(),
    ).rejects.toThrow(/请求已修改，请先保存再执行/);
  });

  it('CasesPage 审核操作使用可控 ModalDialog 替代 window.prompt，且新建态隐藏另存与执行按钮', async () => {
    const user = userEvent.setup();
    const promptSpy = vi.spyOn(window, 'prompt');
    const onLoadCasesPage = vi.fn().mockResolvedValue(undefined);
    const setNotice = vi.fn();
    mockApi.mockResolvedValueOnce({ ok: true });

    const { unmount } = renderWithConfirm(
      <CasesPage
        casesPageData={{
          total: 1,
          offset: 0,
          limit: 50,
          hasMore: false,
          items: [
            {
              id: 'c-rev',
              name: 'BillMapper.selectSummary',
              service: 'acct-core',
              oldScript: 'SELECT 1 FROM DUAL',
              newScript: 'SELECT 1',
              params: {},
              status: '参数已就绪',
            },
          ],
        }}
        casesLoading={false}
        pinnedCase={null}
        services={['acct-core']}
        sources={[]}
        apis={[]}
        latestRunMap={new Map()}
        selectedId="c-rev"
        setSelectedId={vi.fn()}
        selectedIds={new Set(['c-rev'])}
        setSelectedIds={vi.fn()}
        caseSearch=""
        setCaseSearch={vi.fn()}
        caseService=""
        setCaseService={vi.fn()}
        caseFilter=""
        setCaseFilter={vi.fn()}
        casePage={0}
        setCasePage={vi.fn()}
        cap={3}
        setCap={vi.fn()}
        drafts={new Map()}
        busyKey=""
        runAction={noopRunAction}
        setNotice={setNotice}
        onLoadCasesPage={onLoadCasesPage}
        onDraftChange={vi.fn()}
        onDiscardDraft={vi.fn()}
        onSaveCase={vi.fn()}
        onDeleteCase={vi.fn()}
        onOpenNewCaseModal={vi.fn()}
        onShowSqlDiff={vi.fn()}
        onOpenRun={vi.fn()}
        onLinkApi={vi.fn()}
        onEditApi={vi.fn()}
        onAfterRun={vi.fn()}
        onLaunch={vi.fn()}
        openModal={vi.fn()}
        closeModal={vi.fn()}
      />,
    );

    await user.click(screen.getByRole('combobox', { name: '处理用例' }));
    await user.click(screen.getByRole('option', { name: '已确认通过' }));
    expect(promptSpy).not.toHaveBeenCalled();
    expect(screen.getByText('处理 1 条用例')).toBeInTheDocument();

    await user.type(document.getElementById('reviewNoteInput'), '双库核对一致');
    await user.click(screen.getByRole('button', { name: '确认处理' }));

    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('cases/review', {
        ids: ['c-rev'],
        decision: '已确认通过',
        note: '双库核对一致',
      });
      expect(onLoadCasesPage).toHaveBeenCalledWith(
        expect.objectContaining({ refreshMeta: true }),
      );
      expect(setNotice).toHaveBeenCalledWith(
        expect.stringContaining('已确认通过'),
        'success',
      );
    });
    promptSpy.mockRestore();
    unmount();

    // 新建用例态（!id）不渲染「另存为独立用例」与「立即执行」
    renderWithConfirm(
      <CaseEditor
        caseItem={null}
        sources={[]}
        apis={[]}
        cap={3}
        draft={null}
        busyKey=""
        inModal
        onCancel={vi.fn()}
        runAction={noopRunAction}
        setNotice={vi.fn()}
        onDraftChange={vi.fn()}
        onDiscardDraft={vi.fn()}
        onSaveCase={vi.fn()}
        onDeleteCase={vi.fn()}
        onShowSqlDiff={vi.fn()}
        onOpenRun={vi.fn()}
        onLinkApi={vi.fn()}
        onEditApi={vi.fn()}
        onAfterRun={vi.fn()}
      />,
    );
    expect(screen.queryByRole('button', { name: /另存为独立用例/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /立即执行/ })).not.toBeInTheDocument();
  });

  it('ReposPage 外部更新 discovered 全部重复时禁用导入按钮，且支持多选批量配置三态与同库冲突拦截', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();
    const onSave = vi.fn().mockResolvedValue({ repos: [] });
    const onDelete = vi.fn().mockResolvedValue(true);

    const baseProps = {
      repos: [
        {
          id: 'r-exist',
          name: 'acct-core',
          path: '/opt/repos/acct-core',
          project: 'bank',
          source: 'src-ora',
          target: '',
        },
        {
          id: 'r-2',
          name: 'pay-core',
          path: '/opt/repos/pay-core',
          project: '',
          source: '',
          target: '',
        },
      ],
      sources: [
        { id: 'src-ora', name: 'Oracle-SIT', role: 'source', url: 'jdbc:oracle:thin:@//a:1521/orcl' },
        { id: 'src-gs', name: 'GaussDB-UAT', role: 'target', url: 'jdbc:opengauss://b:26000/db' },
      ],
      projectRoot: '/opt/repos',
      setProjectRoot: vi.fn(),
      setDiscovered: vi.fn(),
      busyKey: '',
      setNotice,
      onSave,
      onDelete,
    };

    const { rerender } = renderWithConfirm(
      <ReposPage {...baseProps} discovered={[]} />,
    );

    rerender(
      <ConfirmProvider>
        <ReposPage
          {...baseProps}
          discovered={[
            { name: 'acct-core', path: '/opt/repos/acct-core', project: 'bank' },
          ]}
        />
      </ConfirmProvider>,
    );

    // 打开扫描弹窗：全部重复时已存在仓库禁用勾选，导入按钮禁用并提示均已导入
    await user.click(screen.getByRole('button', { name: /扫描目录导入/ }));
    expect(document.getElementById('discover-repo-0')).toBeDisabled();
    expect(screen.getByRole('button', { name: /导入所选 \(0\)/ })).toBeDisabled();
    expect(screen.getByText(/发现的仓库均已导入/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '取消' }));

    // 表格多选 -> 批量设置项目与 GaussDB 目标库
    await user.click(document.getElementById('repos-select-all'));
    expect(screen.getByText('已选择 2 个微服务')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /批量设置项目 \/ 数据源/ }));
    const projGroup = screen.getByRole('radiogroup', { name: '批量修改所属项目模式' });
    await user.click(within(projGroup).getByRole('radio', { name: '统一修改' }));
    await user.type(document.getElementById('batch-project-input'), '统一账务平台');

    const tgtGroup = screen.getByRole('radiogroup', { name: '批量修改 GaussDB 目标库模式' });
    await user.click(within(tgtGroup).getByRole('radio', { name: '统一修改' }));
    await user.click(document.getElementById('batch-target-select'));
    await user.click(screen.getByRole('option', { name: /GaussDB-UAT/ }));

    await user.click(screen.getByRole('button', { name: /应用到 2 个微服务/ }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledTimes(2);
      expect(onSave).toHaveBeenCalledWith(
        'repos',
        expect.objectContaining({
          id: 'r-exist',
          project: '统一账务平台',
          source: 'src-ora',
          target: 'src-gs',
        }),
      );
      expect(onSave).toHaveBeenCalledWith(
        'repos',
        expect.objectContaining({
          id: 'r-2',
          project: '统一账务平台',
          target: 'src-gs',
        }),
      );
    });
  });

  it('RunsPage CleanupForm 显示精确天数/条数、0/0 清空高危警告，且 !res.meta 分支显式重载第 0 页', async () => {
    const user = userEvent.setup();
    const onLoadRunsPage = vi.fn().mockResolvedValue(undefined);
    const onRefresh = vi.fn().mockResolvedValue({ batches: [] });
    mockApi.mockResolvedValue({ removed: 10 });

    function CleanupHost() {
      const [modalNode, setModalNode] = React.useState(null);
      const [modalOpts, setModalOpts] = React.useState({});
      return (
        <ConfirmProvider>
          <RunsPage
            runsPageData={{ total: 0, offset: 0, limit: 25, hasMore: false, items: [] }}
            runsLoading={false}
            batches={[{ id: 'b-1', name: '批次 1' }]}
            caseOptions={[]}
            runFilter="b-1"
            setRunFilter={vi.fn()}
            runSearch="Order"
            setRunSearch={vi.fn()}
            runPage={2}
            setRunPage={vi.fn()}
            runIds={new Set()}
            setRunIds={vi.fn()}
            busyKey=""
            runAction={noopRunAction}
            setNotice={vi.fn()}
            onOpenRun={vi.fn()}
            onOpenCase={vi.fn()}
            onUpdateMeta={vi.fn()}
            onLoadRunsPage={onLoadRunsPage}
            onRefresh={onRefresh}
            openModal={(n, o) => {
              setModalNode(n);
              setModalOpts(o || {});
            }}
            closeModal={() => setModalNode(null)}
          />
          <ModalDialog
            open={Boolean(modalNode)}
            error=""
            onClose={() => setModalNode(null)}
            title={modalOpts.title}
            size={modalOpts.size}
            footer={modalOpts.footer}
            fullscreenable={modalOpts.fullscreenable}
          >
            {modalNode}
          </ModalDialog>
        </ConfirmProvider>
      );
    }

    render(<CleanupHost />);
    await user.click(screen.getByRole('button', { name: /清理旧记录/ }));

    // 默认 30 天 / 100 条在确认弹窗文案中精确展示
    await user.click(screen.getByRole('button', { name: /确认清理/ }));
    expect(screen.getByText(/保留最近 30 天、至少保留最新 100 条/)).toBeInTheDocument();
    const firstDialog = screen.getByRole('alertdialog');
    await user.click(within(firstDialog).getByRole('button', { name: '取消' }));

    // 改为 0 天 / 0 条触发清空全部高危警告并确认
    const daysInput = document.getElementById('cleanupDays');
    const keepInput = document.getElementById('cleanupKeep');
    await user.clear(daysInput);
    await user.type(daysInput, '0');
    await user.clear(keepInput);
    await user.type(keepInput, '0');

    await user.click(screen.getByRole('button', { name: /确认清理/ }));
    expect(screen.getByText('高危警告：确认清空全部执行记录？')).toBeInTheDocument();
    const wipeDialog = screen.getByRole('alertdialog');
    await user.click(within(wipeDialog).getByRole('button', { name: '确认清空全部' }));

    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith(
        'cleanup',
        expect.objectContaining({ days: 0, keep: 0 }),
      );
      expect(onLoadRunsPage).toHaveBeenCalledWith({
        batchId: '',
        keyword: 'Order',
        page: 0,
      });
    });
  });

  it('PresetsPage 删除当前选中预设时自动重置表单，编辑与保存均正常提示', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();
    const onSave = vi.fn().mockResolvedValue(undefined);
    const initialPresets = [
      { id: 'p-1', scope: 'global', params: { tenantId: '1001' } },
    ];

    const { rerender } = renderWithConfirm(
      <PresetsPage
        repos={[]}
        presets={initialPresets}
        busyKey=""
        runAction={noopRunAction}
        setNotice={setNotice}
        onSave={onSave}
        onDelete={vi.fn()}
      />,
    );

    // 点击表格行「编辑」按钮载入当前预设
    await user.click(screen.getByRole('button', { name: /编辑/ }));
    expect(document.getElementById('defaults')).toHaveValue(
      JSON.stringify({ tenantId: '1001' }, null, 2),
    );

    // 保存触发成功提示
    await user.click(screen.getByRole('button', { name: /保存配置/ }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledWith('presets', {
        id: 'p-1',
        scope: 'global',
        params: { tenantId: '1001' },
      });
      expect(setNotice).toHaveBeenCalledWith('参数配置已保存', 'success');
    });

    // 从 presets 中删除当前选中预设后，编辑器自动清空恢复默认
    rerender(
      <ConfirmProvider>
        <PresetsPage
          repos={[]}
          presets={[]}
          busyKey=""
          runAction={noopRunAction}
          setNotice={setNotice}
          onSave={onSave}
          onDelete={vi.fn()}
        />
      </ConfirmProvider>,
    );
    expect(document.getElementById('defaults')).toHaveValue('{}');
  });

  it('JobsPage 支持双页签（正在进行/历史记录）、空闲自动落点、防消失留驻、紧凑表格筛选勾选批量删除与按条件清理弹窗', async () => {
    const user = userEvent.setup();
    const onBatchDelete = vi.fn().mockResolvedValue(true);
    const onResume = vi.fn().mockResolvedValue(true);
    const onGoPendingCases = vi.fn();

    const { rerender } = renderWithConfirm(
      <JobsPage
        tasks={[
          {
            id: 'job-run-1',
            type: '执行',
            name: '执行批次 #1',
            state: '运行中',
            count: 3,
            total: 5,
            found: 3,
            passed: 2,
            failed: 1,
            updated: '2026-12-26 12:10:00',
          },
          {
            id: 'job-done-1',
            type: '扫描',
            name: '扫描 acct-core',
            state: '完成',
            count: 3,
            total: 3,
            found: 2,
            services: ['acct-core'],
            deep: true,
            updated: '2026-12-26 11:20:00',
          },
          {
            id: 'job-fail-1',
            type: '扫描',
            name: '扫描 billing-svc',
            state: '失败',
            count: 1,
            total: 4,
            found: 0,
            services: ['billing-svc'],
            error: 'Git 仓库无法解析对象',
            updated: '2026-12-26 11:00:00',
          },
          {
            id: 'job-param-1',
            type: '参数',
            name: '参数采样 #1',
            state: '完成',
            count: 4,
            total: 4,
            found: 3,
            pending: 1,
            updated: '2026-12-26 10:30:00',
          },
        ]}
        busyKey=""
        activeScanTaskId="job-fail-1"
        onLogs={vi.fn()}
        onStop={vi.fn()}
        onResume={onResume}
        onDelete={vi.fn()}
        onBatchDelete={onBatchDelete}
        onResults={vi.fn()}
        onShowBatch={vi.fn()}
        onNavigate={vi.fn()}
        onGoPendingCases={onGoPendingCases}
      />,
    );

    // 有活跃任务时默认停留在「正在进行」页签，展示活跃任务卡片
    expect(screen.getByRole('tab', { name: /正在进行/ })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByText('执行批次 #1')).toBeInTheDocument();
    expect(screen.queryByText('扫描 acct-core')).not.toBeInTheDocument();

    // 模拟运行中的任务变为「完成」-> 留驻在「刚刚结束（本次会话留驻）」区，不会凭空消失
    rerender(
      <ConfirmProvider>
        <JobsPage
          tasks={[
            {
              id: 'job-run-1',
              type: '执行',
              name: '执行批次 #1',
              state: '完成',
              count: 5,
              total: 5,
              found: 5,
              passed: 4,
              failed: 1,
              updated: '2026-12-26 12:12:00',
            },
            {
              id: 'job-done-1',
              type: '扫描',
              name: '扫描 acct-core',
              state: '完成',
              count: 3,
              total: 3,
              found: 2,
              services: ['acct-core'],
              deep: true,
              updated: '2026-12-26 11:20:00',
            },
            {
              id: 'job-fail-1',
              type: '扫描',
              name: '扫描 billing-svc',
              state: '失败',
              count: 1,
              total: 4,
              found: 0,
              services: ['billing-svc'],
              error: 'Git 仓库无法解析对象',
              updated: '2026-12-26 11:00:00',
            },
            {
              id: 'job-param-1',
              type: '参数',
              name: '参数采样 #1',
              state: '完成',
              count: 4,
              total: 4,
              found: 3,
              pending: 1,
              updated: '2026-12-26 10:30:00',
            },
          ]}
          busyKey=""
          activeScanTaskId="job-fail-1"
          onLogs={vi.fn()}
          onStop={vi.fn()}
          onResume={onResume}
          onDelete={vi.fn()}
          onBatchDelete={onBatchDelete}
          onResults={vi.fn()}
          onShowBatch={vi.fn()}
          onNavigate={vi.fn()}
          onGoPendingCases={onGoPendingCases}
        />
      </ConfirmProvider>,
    );

    // 留在「正在进行」页签中直接展示防消失留驻区（不把用户强行切走）
    expect(screen.getByRole('tab', { name: /正在进行/ })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByText('刚刚结束（本次会话留驻）')).toBeInTheDocument();
    expect(screen.getByText('执行批次 #1')).toBeInTheDocument();

    // 切换到「历史记录」紧凑表格，验证筛选、搜索、待补参联动与勾选批量删除
    await user.click(screen.getByRole('tab', { name: /历史记录/ }));
    expect(screen.getByText('扫描 acct-core')).toBeInTheDocument();
    expect(screen.getByText('扫描 billing-svc')).toBeInTheDocument();

    // 点击参数任务的「待补参 (1)」触发精准跳转
    await user.click(screen.getByRole('button', { name: /待补参 \(1\)/ }));
    expect(onGoPendingCases).toHaveBeenCalledTimes(1);

    // 状态分段筛选「失败/已中止」
    await user.click(screen.getByRole('radio', { name: /失败\/已中止 \(1\)/ }));
    expect(screen.queryByText('扫描 acct-core')).not.toBeInTheDocument();
    expect(screen.getByText('扫描 billing-svc')).toBeInTheDocument();

    // 勾选当前行并触发批量删除确认弹窗（含当前扫描批次告警）
    await user.click(screen.getByRole('checkbox', { name: '选择任务 扫描 billing-svc' }));
    await user.click(screen.getByRole('button', { name: /删除所选 \(1\)/ }));
    expect(screen.getByText('确认删除选中的 1 条历史任务？')).toBeInTheDocument();
    expect(screen.getByText(/当前视图联动影响/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '确认删除 1 条' }));
    expect(onBatchDelete).toHaveBeenCalledWith(['job-fail-1']);

    // 打开「按条件清理历史」弹窗并确认提交
    onBatchDelete.mockClear();
    await user.click(screen.getByRole('button', { name: /按条件清理历史/ }));
    expect(screen.getByText('按条件批量清理历史任务')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /确认清理 4 条任务/ }));
    expect(onBatchDelete).toHaveBeenCalledWith(
      expect.arrayContaining(['job-run-1', 'job-done-1', 'job-fail-1', 'job-param-1']),
    );
  });

  it('DriversPage 与 SourcesPage 支持内网 HTTP 剪贴板降级、JDBC 参数保留往返与 SQL 用例引用拦截', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();
    const onDelete = vi.fn();
    mockApi.mockResolvedValue({ datasources: [] });

    const origClipboardDescriptor = Object.getOwnPropertyDescriptor(
      navigator,
      'clipboard',
    );
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: undefined,
    });
    const origExecCommand = document.execCommand;
    document.execCommand = vi.fn().mockReturnValue(true);

    try {
      const { unmount: unmountDrivers } = renderWithConfirm(
        <DriversPage
          drivers={[
            {
              id: 'drv-1',
              name: 'oracle-driver.jar',
              file: 'drv-1.jar',
              class: 'oracle.jdbc.OracleDriver',
            },
          ]}
          sources={[]}
          busyKey=""
          setNotice={setNotice}
          onRefresh={vi.fn()}
          onDelete={vi.fn()}
          onNavigate={vi.fn()}
        />,
      );

      await user.click(
        screen.getByRole('button', { name: /复制驱动类名 oracle\.jdbc\.OracleDriver/ }),
      );
      await waitFor(() => {
        expect(document.execCommand).toHaveBeenCalledWith('copy');
      });
      unmountDrivers();

      // SourcesPage: JDBC 查询参数保留往返 + SQL 用例引用块展示与删除拦截
      renderWithConfirm(
        <SourcesPage
          sources={[
            {
              id: 'src-pg',
              name: 'GaussDB-Param',
              role: 'target',
              driver: 'builtin-opengauss-jdbc',
              url: 'jdbc:opengauss://10.20.9.40:26000/pay_db?currentSchema=public&ssl=true',
              user: 'pay_user',
              schema: '',
              caseRefCount: 2,
            },
          ]}
          drivers={[
            {
              id: 'builtin-opengauss-jdbc',
              name: 'openGauss / GaussDB 内置驱动 (opengauss-jdbc 5.1.0)',
              file: 'builtin:classpath',
              class: 'org.opengauss.Driver',
            },
          ]}
          repos={[]}
          busyKey=""
          setNotice={setNotice}
          onSave={vi.fn().mockResolvedValue({})}
          onDelete={onDelete}
          onNavigate={vi.fn()}
        />,
      );

      // 编辑弹窗展开连接串生成器 -> 修改端口后生成 -> 保留原始 ?currentSchema=public&ssl=true 后缀
      await user.click(screen.getByRole('button', { name: /编辑/ }));
      await user.click(screen.getByRole('button', { name: /可视化生成 \/ 解析 JDBC 连接串/ }));
      const portInput = document.getElementById('odbport');
      await user.clear(portInput);
      await user.type(portInput, '26001');
      await user.click(screen.getByRole('button', { name: /生成并填入 JDBC URL/ }));
      expect(document.getElementById('surl')).toHaveValue(
        'jdbc:opengauss://10.20.9.40:26001/pay_db?currentSchema=public&ssl=true',
      );
      await user.click(screen.getByRole('button', { name: '取消' }));

      // SQL 用例引用（caseRefCount: 2）触发删除拦截并展示 SQL 用例引用信息
      const row = screen.getByText('GaussDB-Param').closest('tr');
      await user.click(within(row).getByRole('button', { name: /删除/ }));
      expect(screen.getByText('无法删除：数据源正被引用')).toBeInTheDocument();
      const blockedDialog = screen.getByRole('dialog');
      expect(blockedDialog.textContent).toMatch(/2\s*条\s*SQL/);
      expect(
        within(blockedDialog).getByRole('button', { name: /前往 SQL 用例调整/ }),
      ).toBeInTheDocument();
      expect(onDelete).not.toHaveBeenCalled();
    } finally {
      document.execCommand = origExecCommand;
      if (origClipboardDescriptor) {
        Object.defineProperty(navigator, 'clipboard', origClipboardDescriptor);
      } else {
        delete navigator.clipboard;
      }
    }
  });
});
