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
  localStorage.removeItem('dbmt.source.addressMode');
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
    expect(screen.getByText('内置保护')).toBeInTheDocument();

    // 分段筛选与关键词搜索
    await user.click(screen.getByRole('radio', { name: /自定义/ }));
    expect(screen.queryByText(/Oracle 内置驱动/)).not.toBeInTheDocument();
    expect(screen.getByText('custom-used.jar')).toBeInTheDocument();

    await user.type(document.getElementById('driverSearch'), 'FreeDriver');
    expect(screen.queryByText('custom-used.jar')).not.toBeInTheDocument();
    expect(screen.getByText('custom-free.jar')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '清空输入' }));
    await user.click(screen.getByRole('radio', { name: /全部/ }));

    // 关联数据源直接在行下方展开，允许同时对照多个驱动
    await user.click(screen.getByRole('button', { name: /1 个数据源/ }));
    expect(screen.getByText('Oracle-SIT-账务主库')).toBeInTheDocument();
    await user.click(screen.getByText('custom-free.jar'));
    expect(screen.getAllByRole('button', { name: '收起' })).toHaveLength(2);
    expect(screen.getByText('drv-free.jar')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '全部收起' }));
    expect(screen.queryByText('Oracle-SIT-账务主库')).not.toBeInTheDocument();
    expect(screen.queryByText('drv-free.jar')).not.toBeInTheDocument();
    await user.type(document.getElementById('driverSearch'), 'drv-used.jar');
    expect(screen.queryByText('custom-free.jar')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '清空输入' }));

    // 被引用驱动只提供查看引用
    const usedRow = screen.getByText('custom-used.jar').closest('tr');
    expect(within(usedRow).queryByRole('button', { name: /删除/ })).toBeNull();
    await user.click(within(usedRow).getByRole('button', { name: '查看引用' }));
    expect(screen.getByText('Oracle-SIT-账务主库')).toBeInTheDocument();
    expect(onDelete).not.toHaveBeenCalled();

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
    await user.click(screen.getByRole('button', { name: /测试筛选结果.*1/ }));
    const rowTests = () => mockApi.mock.calls.filter(([name, p]) => name === 'testConnection' && !p.url);
    expect(rowTests()).toEqual([['testConnection', { id: 'src-gauss' }]]);

    await user.click(screen.getByRole('radio', { name: /全部/ }));
    await user.type(document.getElementById('sourceSearch'), 'ORCLPDB1');
    expect(screen.getByText('Oracle-SIT-账务主库')).toBeInTheDocument();
    expect(screen.queryByText('GaussDB-UAT-支付目标库')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /测试筛选结果.*1/ }));
    expect(rowTests()[1][1].id).toBe('src-ora');
    fireEvent.change(document.getElementById('sourceSearch'), { target: { value: 'no-such-source' } });
    expect(screen.getByRole('button', { name: /测试筛选结果.*0/ })).toBeDisabled();
    await user.click(screen.getByRole('button', { name: '清空输入' }));
    expect(screen.getByRole('button', { name: /测试全部.*2/ })).toBeEnabled();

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

    // 行内诊断保留列表上下文
    await user.click(within(gaussRow).getByRole('button', { name: /测试/ }));
    const diagBtn = await screen.findByRole('button', { name: /失败 · 诊断/ });
    await user.click(diagBtn);
    expect(screen.getByText('连接失败诊断')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(gaussRow.nextElementSibling).toHaveTextContent('连接失败诊断');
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

    await user.type(document.getElementById('sname'), '-2');
    await user.click(screen.getByRole('button', { name: /保存数据源/ }));
    expect(mockApi.mock.calls.filter(([name, p]) => name === 'testConnection' && p.url)).toHaveLength(1);
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledWith(
        'sources',
        expect.objectContaining({
          name: 'Oracle-SIT-New-2',
          driver: 'builtin-oracle-ojdbc8',
          role: 'source',
          url: 'jdbc:oracle:thin:@//10.0.0.8:1521/ORCL',
          password: 'Secret@1',
        }),
      );
    });
  });

  it('保存前自动测试，失败可显式继续，修改连接后重新测试并保留录入偏好', async () => {
    const user = userEvent.setup();
    const onSave = vi.fn().mockResolvedValue({});
    const test = vi.fn().mockRejectedValueOnce(new Error('timeout')).mockResolvedValue({ product: 'Oracle' });
    mockApi.mockImplementation((name, payload) => name === 'testConnection' ? test(payload) : Promise.resolve({}));
    renderWithConfirm(
      <SourcesPage
        drivers={[{ id: 'builtin-oracle', name: 'Oracle', class: 'oracle.jdbc.OracleDriver' }]}
        sources={[{ id: 'one', name: 'demo', role: 'source', driver: 'builtin-oracle',
          url: 'jdbc:oracle:thin:@//db.example:1521/orders?x=1' }]}
        onSave={onSave}
      />,
    );
    const click = name => user.click(screen.getByRole('button', { name }));
    await click('编辑');
    expect(document.getElementById('odbport')).toBeNull();
    await click(/分项填写/);
    await click('测试并保存');
    expect(onSave).not.toHaveBeenCalled();
    await click('仍然保存');
    expect(onSave).toHaveBeenCalledTimes(1);
    expect(test).toHaveBeenCalledTimes(1);
    expect(screen.getByText('失败 · 诊断')).toBeInTheDocument();

    await click('编辑');
    expect(document.getElementById('odbport')).toHaveValue('1521');
    await click('测试连接');
    fireEvent.change(document.getElementById('odbport'), { target: { value: '1522' } });
    const url = 'jdbc:oracle:thin:@//db.example:1522/orders?x=1';
    expect(document.getElementById('surl')).toHaveValue(url);
    await click(/切换为完整地址/);
    await click('测试并保存');
    expect(test).toHaveBeenCalledTimes(3);
    expect(test).toHaveBeenLastCalledWith(expect.objectContaining({ url }));
    expect(onSave).toHaveBeenLastCalledWith('sources', expect.objectContaining({ url }));
    expect(screen.queryByText('失败 · 诊断')).toBeNull();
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
    expect(mockApi).not.toHaveBeenCalledWith('branches', expect.anything());
    await user.click(screen.getByRole('button', { name: '立即检测' }));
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
    expect(document.getElementById('discover-hide-existing')).toHaveAttribute('data-state', 'checked');
    expect(document.getElementById('discover-repo-1')).toBeNull();
    await user.click(document.getElementById('discover-hide-existing'));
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
    await user.click(within(acctRow).getByRole('button', { name: /移除/ }));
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

    // PresetsPage scope list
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

    await user.click(screen.getByRole('button', { name: /全局默认/ }));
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

    // McpPage SwitchCard + 底部悬浮未保存条保存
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
    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(document.getElementById('mcp-compact-catalog'));
    await user.click(screen.getByRole('button', { name: /保存并生效/ }));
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

  it('McpPage 支持内网 HTTP 剪贴板降级、NumberStepper 键盘输入 25000、按范围恢复默认弹窗与保存提示', async () => {
    const user = userEvent.setup();
    const initialMcp = {
      enabled: true,
      compactCatalog: true,
      maxResponseChars: 12000,
      guide: 'custom guide',
      defaultGuide: 'default guide',
      rules: { list_services: 'custom rule' },
      defaultRules: { list_services: 'default rule' },
      defaultMaxResponseChars: 12000,
      defaultCompactCatalog: true,
      audit: [],
    };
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
          mcp={initialMcp}
          busyKey=""
          runAction={noopRunAction}
          setNotice={setNotice}
          onEditMcp={onEditMcp}
        />,
      );

      // 内网 HTTP（navigator.clipboard === undefined）在接入配置弹窗降级复制成功并提示
      await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
      const connectDialog = screen.getByRole('region', { name: /客户端接入配置/ });
      await user.click(
        within(connectDialog).getByRole('button', { name: /复制当前配置/ }),
      );
      await waitFor(() => {
        expect(document.execCommand).toHaveBeenCalledWith('copy');
        expect(setNotice).toHaveBeenCalledWith(
          expect.stringContaining('已复制客户端接入配置'),
          'success',
        );
      });
      await user.click(
        within(connectDialog).getByRole('button', { name: '关闭' }),
      );

      // NumberStepper 支持直接键入 25000（不再被 min=2000 首位截断）并通过悬浮条保存
      await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
      const budgetInput = document.getElementById('mcp-budget');
      await user.clear(budgetInput);
      await user.type(budgetInput, '25000');
      expect(budgetInput).toHaveValue('25000');

      await user.click(screen.getByRole('button', { name: /保存并生效/ }));
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith(
          expect.objectContaining({ maxResponseChars: 25000 }),
        );
        expect(setNotice).toHaveBeenCalledWith(
          'MCP 运行策略与工具规则已保存并实时生效',
          'success',
        );
      });

      // 按范围恢复默认弹窗（Modal 3）默认勾选已自定义的指引与工具说明，不误重置运行策略
      onEditMcp.mockClear();
      await user.click(screen.getByRole('button', { name: /恢复默认配置/ }));
      expect(onEditMcp).not.toHaveBeenCalled();
      expect(screen.getByText('恢复 MCP 默认配置')).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: /确认恢复选中项 \(2\)/ }));
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith({
          resetGuide: true,
          resetRules: true,
        });
        expect(setNotice).toHaveBeenCalledWith(
          expect.stringContaining('已恢复系统默认'),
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
    await user.click(screen.getByRole('button', { name: /批量执行（2）/ }));
    await user.type(screen.getByLabelText('原系统 · Oracle'), 'https://old.example');
    await user.type(screen.getByLabelText('迁移后 · GaussDB'), 'https://new.example');
    await user.click(screen.getByRole('button', { name: '确认执行两端' }));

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

  it('ReposPage 仅保留匹配勾选，手动检测全部仓库并支持失败重试', async () => {
    const user = userEvent.setup();
    const repos = ['api', 'job', 'core', 'sync'].map(name => ({ id: name, name, path: '/repos/' + name }));
    let active = 0;
    let peak = 0;
    let broken = true;
    mockApi.mockImplementation(async (_, { path }) => {
      peak = Math.max(peak, ++active);
      await new Promise(resolve => setTimeout(resolve, 15));
      active--;
      if (broken && path === '/repos/api') throw new Error('missing');
      return [{ name: 'main', type: 'branch', current: true }];
    });
    renderWithConfirm(<ReposPage repos={repos} />);
    expect(mockApi).not.toHaveBeenCalled();
    await user.click(document.getElementById('repos-select-all'));
    const search = document.getElementById('repoSearch');
    fireEvent.change(search, { target: { value: 'api' } });
    expect(screen.getByText('已选择 1 个微服务')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /检测全部/ }));
    await waitFor(() => expect(mockApi).toHaveBeenCalledTimes(4));
    expect(peak).toBeLessThanOrEqual(3);
    const retry = await screen.findByRole('button', { name: /路径不可达/ });
    await waitFor(() => expect(retry).toBeEnabled());
    broken = false;
    await user.click(retry);
    const refresh = await screen.findByRole('button', { name: '刷新 api 的 Git 状态' });
    expect(refresh).toHaveAttribute('title', expect.stringContaining('个分支'));
    expect(refresh).not.toHaveTextContent('title=');
    fireEvent.change(search, { target: { value: '' } });
    expect(screen.getByText('已选择 1 个微服务')).toBeInTheDocument();
    expect(document.getElementById('repo-select-core')).toHaveAttribute('data-state', 'unchecked');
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
          apiEnv: { prefix: '/account' },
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
    expect(document.getElementById('discover-repo-0')).toBeNull();
    await user.click(document.getElementById('discover-hide-existing'));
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

    const preview = screen.getByText(/变更预览/).closest('details');
    expect(preview.open).toBe(false);
    await user.click(within(preview).getByText(/变更预览/));
    expect(preview.textContent).toContain('bank → 统一账务平台');
    expect(preview.textContent).toContain('未绑定 → GaussDB-UAT');
    await user.click(screen.getByRole('button', { name: /应用到 2 个微服务/ }));
    await waitFor(() => {
      expect(onSave).toHaveBeenCalledTimes(2);
      expect(onSave).toHaveBeenCalledWith(
        'repos',
        expect.objectContaining({
          id: 'r-exist',
        apiEnv: { prefix: '/account' },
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

  it('报告详情与勾选独立，按全量技术结果筛选，导出预览保持敏感项关闭', async () => {
    const user = userEvent.setup();
    const load = vi.fn();
    const open = vi.fn();
    const item = {id:'m',name:'订单查询',status:'存在差异',retryStatus:'执行通过',
      retry:{id:'r',status:'执行通过',oracleCount:12,gaussCount:12}};
    mockApi.mockResolvedValue({items:[item],total:42});
    render(<ConfirmProvider><RunsPage latest setLatest={vi.fn()} setFacet={vi.fn()}
      runsPageData={{items:[item],total:42,counts:{存在差异:42}}} runSearch="" runPage={1}
      runIds={new Set()} setRunIds={vi.fn()} setRunPage={vi.fn()} onLoadRunsPage={load}
      onOpenRun={open} runAction={noopRunAction}/></ConfirmProvider>);
    const detail = screen.getByRole('button',{name:'详情'});
    await user.click(detail);
    expect(detail.getAttribute('aria-expanded')).toBe('true');
    expect(screen.getByRole('checkbox',{name:'选择记录'}).getAttribute('aria-checked')).toBe('false');
    await user.click(screen.getByRole('button',{name:'复测详情'}));
    expect(open).toHaveBeenCalledWith('r');
    await user.click(detail);
    expect(detail.getAttribute('aria-expanded')).toBe('false');
    await user.click(screen.getByRole('button',{name:/存在差异.*42/}));
    expect(load).toHaveBeenCalledWith({latest:true,facet:{manual:false,category:'存在差异'},page:0});
    await user.click(screen.getByRole('button',{name:'导出报告'}));
    expect(await screen.findByText(/导出内容预览.*42/)).toBeTruthy();
    expect(screen.getByRole('checkbox',{name:'SQL 原文'}).getAttribute('aria-checked')).toBe('false');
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

    // 切换 JSON 查看当前预设
    await user.click(screen.getByRole('button', { name: 'JSON' }));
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

    await user.click(screen.getByRole('combobox', { name: '历史任务状态筛选' }));
    await user.click(screen.getByRole('option', { name: /失败\/已中止 \(1\)/ }));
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
    fireEvent.change(screen.getByLabelText(/结束距今至少/), {target:{value:'0'}});
    await user.click(screen.getByRole('button', { name: /预选 4 条并返回列表/ }));
    expect(onBatchDelete).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: /删除所选 \(4\)/ }));
    await user.click(screen.getByRole('button', { name: '确认删除 4 条' }));
    expect(onBatchDelete).toHaveBeenCalledWith(
      expect.arrayContaining(['job-run-1', 'job-done-1', 'job-fail-1', 'job-param-1']),
    );
  });

  it('任务全选区分当前页和筛选结果，跨筛选提醒并排除运行任务', async () => {
    const user = userEvent.setup();
    const remove = vi.fn().mockResolvedValue(true);
    const tasks = Array.from({length:13},(_,i)=>({
      name:'批次'+i,id:'j'+i,type:'执行',state:i===12?'运行中':'完成',count:1,total:1,
    }));
    renderWithConfirm(<JobsPage tasks={tasks} onBatchDelete={remove}/>);
    await user.click(screen.getByRole('tab',{name:/历史记录/}));
    await user.click(screen.getByRole('checkbox',{name:'全选当前页'}));
    expect(screen.getByText('删除所选 (10)')).toBeInTheDocument();
    await user.click(screen.getByRole('checkbox',{name:/全选筛选结果/}));
    expect(screen.getByText('删除所选 (12)')).toBeInTheDocument();
    fireEvent.change(screen.getByPlaceholderText(/搜索任务名/),{target:{value:'批次11'}});
    await user.click(screen.getByRole('checkbox',{name:/全选筛选结果/}));
    await user.click(screen.getByText('删除所选 (11)'));
    expect(screen.getByText(/跨筛选提醒/)).toBeInTheDocument();
    await user.click(screen.getByText('确认删除 11 条'));
    expect(remove).toHaveBeenCalledWith(tasks.slice(0,11).map(t=>t.id));
  });

  it('历史行日志可筛选和放大，执行续跑需要明确许可', async () => {
    const user = userEvent.setup();
    const onLogs=vi.fn();
    mockApi.mockResolvedValue({log:['开始读取','查询失败']});
    const tasks=[true,false].map((resumeAllowed,i)=>({
      name:'订单'+i,id:'x'+i,type:'执行',state:'已中止',count:1,total:2,resumeAllowed,
    }));
    renderWithConfirm(<JobsPage tasks={tasks} onLogs={onLogs} onResume={vi.fn()}/>);
    expect(screen.getAllByRole('button',{name:'续跑'})).toHaveLength(1);
    await user.click(screen.getAllByText('日志')[0]);
    await screen.findByText(/开始读取/);
    await user.click(screen.getByText('只看异常'));
    expect(screen.queryByText(/开始读取/)).not.toBeInTheDocument();
    await user.click(screen.getByText('放大查看'));
    expect(onLogs).toHaveBeenCalledWith('x0');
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

  it('McpPage 回归：parseExact 命中率解包、探测严格校验 JSON-RPC 错误、按范围恢复与预算调大保留未保存草稿、审计分页', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();

    const auditList = Array.from({ length: 25 }, (_, i) => ({
      time: `2026-12-26 10:00:${String(i).padStart(2, '0')}`,
      tool: i === 24 ? 'get_table_metadata' : `tool_${i + 1}`,
      ok: true,
      ms: 42 + i,
      responseChars: i === 24 ? 11800 : 320,
      ...(i === 24
        ? { truncated: true, rawChars: 18500, budgetChars: 12000 }
        : {}),
    }));

    const baseMcp = {
      enabled: true,
      compactCatalog: true,
      maxResponseChars: 12000,
      guide: 'system default guide',
      defaultGuide: 'system default guide',
      rules: {
        list_services: 'default list_services',
        run_select_tests: 'default run_select_tests',
      },
      defaultRules: {
        list_services: 'default list_services',
        run_select_tests: 'default run_select_tests',
      },
      defaultMaxResponseChars: 12000,
      defaultCompactCatalog: true,
      metadataCache: {
        size: 4,
        hits: 3,
        misses: 3,
        hitRate: { $type: 'decimal', value: '0.5' },
        ttlSeconds: 300,
      },
      audit: auditList,
    };

    const origFetch = globalThis.fetch;
    const fetchMock = vi
      .fn()
      // 1st probe: HTTP 200 JSON-RPC error must fail cleanly (NOT false-pass)
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => ({
          jsonrpc: '2.0',
          id: 1,
          error: { code: -32603, message: 'internal boom' },
        }),
      })
      // 2nd probe: valid initialize + tools/list batch succeeds
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => [
          {
            jsonrpc: '2.0',
            id: 1,
            result: {
              protocolVersion: '2025-11-25',
              serverInfo: { version: '0.9.0' },
            },
          },
          {
            jsonrpc: '2.0',
            id: 2,
            result: {
              tools: [{ name: 'list_services' }, { name: 'run_select_tests' }],
            },
          },
        ],
      });
    globalThis.fetch = fetchMock;

    try {
      let currentMcp = baseMcp;
      const onEditMcp = vi.fn().mockImplementation(async (patch) => {
        if (patch.maxResponseChars) {
          currentMcp = { ...currentMcp, maxResponseChars: patch.maxResponseChars };
        }
        return currentMcp;
      });

      const { rerender } = renderWithConfirm(
        <McpPage
          mcp={currentMcp}
          busyKey=""
          runAction={noopRunAction}
          setNotice={setNotice}
          onEditMcp={onEditMcp}
        />,
      );

      // 1. parseExact decimal object ({ $type: 'decimal', value: '0.5' }) renders 50% (not '—')
      await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
      await user.click(screen.getByText('元数据缓存与审计记录'));
      expect(screen.getByText('50%')).toBeInTheDocument();

      // 2. Modal 1 connectivity probe rejects HTTP 200 JSON-RPC error, then passes valid response
      await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
      const connectDialog = screen.getByRole('region', { name: /客户端接入配置/ });
      await user.click(
        within(connectDialog).getByRole('button', { name: /立即探测 \/mcp/ }),
      );
      await waitFor(() => {
        expect(within(connectDialog).getByText(/探测失败/)).toBeInTheDocument();
        expect(
          within(connectDialog).getByText(/JSON-RPC 错误 \(-32603\)：internal boom/),
        ).toBeInTheDocument();
      });
      expect(within(connectDialog).queryByText(/握手成功/)).not.toBeInTheDocument();

      await user.click(
        within(connectDialog).getByRole('button', { name: /立即探测 \/mcp/ }),
      );
      await waitFor(() => {
        expect(within(connectDialog).getByText(/握手成功/)).toBeInTheDocument();
        expect(within(connectDialog).getByText(/2025-11-25/)).toBeInTheDocument();
      });
      await user.click(
        within(connectDialog).getByRole('button', { name: '关闭' }),
      );

      // 3. Modal 3 granular reset works on draft-only edits AND preserves unchecked drafts
      const guideEl = document.getElementById('guide');
      await user.clear(guideEl);
      await user.type(guideEl, 'unsaved draft guide');
      await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));
      await user.click(screen.getByText('list_services'));
      const toolDesc = document.getElementById('mcp-modal-tool-desc');
      await user.clear(toolDesc);
      await user.type(toolDesc, 'unsaved draft rule');

      await user.click(screen.getByRole('button', { name: /恢复默认配置/ }));
      const resetDialog = screen.getByRole('dialog');
      // Uncheck reset-rules so ONLY guide is reset while rules draft stays intact
      await user.click(document.getElementById('reset-rules'));
      await user.click(
        within(resetDialog).getByRole('button', { name: /确认恢复选中项 \(1\)/ }),
      );
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith({ resetGuide: true });
      });
      await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
      expect(document.getElementById('guide')).toHaveValue('system default guide');
      // Unchecked tool draft is preserved (sticky dirty bar still reports 1 项工具说明)
      expect(screen.getByText(/1 项工具说明/)).toBeInTheDocument();

      // 4. Edit guide draft again -> Tab 3 pagination (20/page across 25 rows) -> Modal 7 budget bump preserves guide draft
      const guideEl2 = document.getElementById('guide');
      await user.clear(guideEl2);
      await user.type(guideEl2, 'keep-my-unsaved-guide');

      await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
      expect(screen.getByText(/显示第 1–20 条 \/ 共 25 条/)).toBeInTheDocument();
      expect(screen.getByText('1 / 2')).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: '下一页' }));
      expect(screen.getByText(/显示第 21–25 条 \/ 共 25 条/)).toBeInTheDocument();
      expect(screen.getByText('2 / 2')).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: '上一页' }));
      expect(screen.getByText('1 / 2')).toBeInTheDocument();

      // Open Modal 7 for the truncated latest call (get_table_metadata)
      const latestRow = screen.getByText('get_table_metadata').closest('tr');
      await user.click(within(latestRow).getByRole('button',{name:/^详情/}));
      await user.click(
        screen.getByRole('button', { name: /诊断详情/ }),
      );
      const auditDialog = screen.getByRole('dialog');
      expect(
        within(auditDialog).getByText(/调用时上限 12,000 字符/),
      ).toBeInTheDocument();
      await user.click(
        within(auditDialog).getByRole('button', {
          name: /一键调大预算至 24,000/,
        }),
      );
      await waitFor(() => {
        expect(onEditMcp).toHaveBeenCalledWith({ maxResponseChars: 24000 });
      });
      rerender(
        <ConfirmProvider>
          <McpPage
            mcp={currentMcp}
            busyKey=""
            runAction={noopRunAction}
            setNotice={setNotice}
            onEditMcp={onEditMcp}
          />
        </ConfirmProvider>,
      );

      await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
      expect(document.getElementById('guide')).toHaveValue('keep-my-unsaved-guide');
      expect(document.getElementById('mcp-budget')).toHaveValue('24000');
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('扫描结果行内对比、删除只读、跨筛选勾选及精确导入回执', async () => {
    const user = userEvent.setup();
    const onImportCases = vi.fn().mockResolvedValue(['a']);
    const show = vi.fn();
    const rows = [
      { id:'a', name:'findOrders', oldScript:'SELECT 1', newScript:'SELECT 2', status:'待确认' },
      { id:'b', name:'countOrders', newScript:'SELECT 3', status:'待确认' },
      { id:'c', name:'legacy', oldRaw:'SELECT 4', status:'待确认' },
    ];
    renderWithConfirm(<ScanPage scanResult={rows} onImportCases={onImportCases} onShowImported={show}/>);
    await user.click(screen.getByRole('tab',{name:/变更结果与导入/}));
    expect(screen.getByRole('checkbox',{name:'选择 legacy'})).toBeDisabled();
    await user.click(screen.getAllByText('查看差异')[0]);
    expect(screen.getByText('复制目标')).toBeInTheDocument();
    await user.click(screen.getByRole('radio',{name:'新增'}));
    expect(screen.getByText(/筛选外 1/)).toBeInTheDocument();
    await user.click(screen.getByText(/加入测试用例/));
    await user.click(within(screen.getByRole('dialog')).getByText(/确认导入 \(/));
    await user.click(await screen.findByText('查看本次用例'));
    expect(show).toHaveBeenCalledWith(['a']);
    expect(onImportCases).toHaveBeenCalledWith(rows.slice(0,2),{stayOnPage:true});
  });

  it('生成接口草稿默认全选去重的新接口并显示半选状态', async () => {
    const user = userEvent.setup();
    const endpoints = ['/a','/a','/b'].map(path=>({path,method:'GET'}));
    renderWithConfirm(<ScanPage scanResult={[{id:'s',name:'orders',endpoints}]} />);
    await user.click(screen.getByRole('tab',{name:/变更结果与导入/}));
    await user.click(screen.getByText('生成接口草稿'));
    const modal = within(screen.getByRole('dialog'));
    const all = modal.getByRole('checkbox',{name:'全选新接口'});
    expect(all).toBeChecked();
    expect(modal.getAllByRole('checkbox')).toHaveLength(3);
    await user.click(modal.getByRole('checkbox',{name:'GET /b'}));
    expect(all).toHaveAttribute('aria-checked','mixed');
    await user.click(all);
    expect(all).toBeChecked();
  });

  it('ScanPage 回归：缺省 props 不循环、三页签切换、真实 <include> 识别、切换单服务批次自动重置 resService、单分支单提交预检取消不污染配置', async () => {
    const user = userEvent.setup();
    const setScanLists = vi.fn();
    const setScanSettings = vi.fn();

    const repos = [
      { id: 'r-1', name: 'svc-a', path: '/opt/repos/svc-a', project: 'core' },
    ];

    // 1. Default-prop stability (omitting scanResult / scanChanges / tasks / scanLists / scanBranches / scanSettings)
    const { rerender } = renderWithConfirm(
      <ScanPage
        repos={repos}
        sources={[]}
        caseOptions={[]}
        setScanLists={setScanLists}
        setScanSettings={setScanSettings}
        scanDeep={false}
        setScanDeep={vi.fn()}
        busyKey=""
        runAction={noopRunAction}
        setNotice={vi.fn()}
        onLaunch={vi.fn()}
        onImportCases={vi.fn()}
      />,
    );

    // 2. 3-tab switching (config -> tasks -> results -> config)
    const configTab = screen.getByRole('tab', { name: /选择服务与版本/ });
    const tasksTab = screen.getByRole('tab', { name: /扫描进度与记录/ });
    const resultsTab = screen.getByRole('tab', { name: /变更结果与导入/ });
    expect(configTab).toHaveAttribute('aria-selected', 'true');
    await user.click(tasksTab);
    expect(tasksTab).toHaveAttribute('aria-selected', 'true');
    await user.click(resultsTab);
    expect(resultsTab).toHaveAttribute('aria-selected', 'true');
    await user.click(configTab);
    expect(configTab).toHaveAttribute('aria-selected', 'true');

    // 3. Modal ① single-branch with only 1 commit -> ok: false without mutating Tab 1 state on cancel
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'branches') {
        return [{ name: 'main', current: true, commitId: 'aaaa1111' }];
      }
      if (endpoint === 'commits') {
        return [{ id: 'aaaa1111', parent: '', message: 'initial commit' }];
      }
      return [];
    });

    await user.click(
      screen.getByRole('button', { name: /批量配置 \/ 跨分支对比/ }),
    );
    const batchDialog = screen.getByRole('dialog');
    await user.click(
      within(batchDialog).getByRole('button', { name: /单分支最新提交模式/ }),
    );
    await user.click(
      within(batchDialog).getByRole('button', { name: /拉取最新分支并预检/ }),
    );
    await waitFor(() => {
      expect(
        within(batchDialog).getByText(/该分支仅 1 条提交，无父提交可对比/),
      ).toBeInTheDocument();
    });
    expect(
      within(batchDialog).getByRole('button', { name: /应用到 0 个微服务并勾选/ }),
    ).toBeDisabled();
    await user.click(within(batchDialog).getByRole('button', { name: '取消' }));
    expect(setScanLists).not.toHaveBeenCalled();
    expect(setScanSettings).not.toHaveBeenCalled();

    // 4. Real <include> tag detection + resService auto-reset when switching to single-service batch
    const multiServiceResults = [
      {
        id: 'scan-1',
        name: 'OrderMapper.selectPlain',
        service: 'svc-a',
        path: 'mapper/OrderMapper.xml',
        status: '待确认',
        oldRaw: '<select id="selectPlain">SELECT * FROM t_ord</select>',
        newRaw: '<select id="selectPlain">SELECT * FROM t_ord</select>',
        oldScript: 'SELECT * FROM t_ord',
        newScript: 'SELECT * FROM t_ord',
      },
      {
        id: 'scan-2',
        name: 'BillMapper.selectWithInclude',
        service: 'svc-b',
        path: 'mapper/BillMapper.xml',
        status: '待确认',
        oldRaw:
          '<select id="selectWithInclude">SELECT <include refid="BaseCols"/> FROM t_bill</select>',
        newRaw:
          '<select id="selectWithInclude">SELECT <include refid="BaseCols"/> FROM t_bill</select>',
        oldScript: 'SELECT id FROM t_bill',
        newScript: 'SELECT id FROM t_bill',
      },
    ];

    rerender(
      <ConfirmProvider>
        <ScanPage
          repos={repos}
          sources={[]}
          caseOptions={[]}
          scanResult={multiServiceResults}
          scanChanges={[]}
          setScanLists={setScanLists}
          setScanSettings={setScanSettings}
          scanDeep={false}
          setScanDeep={vi.fn()}
          busyKey=""
          runAction={noopRunAction}
          setNotice={vi.fn()}
          onLaunch={vi.fn()}
          onImportCases={vi.fn()}
        />
      </ConfirmProvider>,
    );

    await user.click(screen.getByRole('tab', { name: /变更结果与导入/ }));
    const plainRow = screen.getByText('OrderMapper.selectPlain').closest('tr');
    const includeRow = screen.getByText('BillMapper.selectWithInclude').closest('tr');
    expect(within(plainRow).queryByText(/含 <include>/)).not.toBeInTheDocument();
    expect(within(includeRow).getByText(/含 <include>/)).toBeInTheDocument();

    // Filter results to svc-b, then switch scanResult to a single-service batch (svc-a only)
    await user.click(
      screen.getByText('全部微服务 (2)').closest('[role="combobox"]'),
    );
    await user.click(screen.getByRole('option', { name: 'svc-b' }));
    expect(screen.queryByText('OrderMapper.selectPlain')).not.toBeInTheDocument();
    expect(screen.getByText('BillMapper.selectWithInclude')).toBeInTheDocument();

    rerender(
      <ConfirmProvider>
        <ScanPage
          repos={repos}
          sources={[]}
          caseOptions={[]}
          scanResult={[multiServiceResults[0]]}
          scanChanges={[]}
          setScanLists={setScanLists}
          setScanSettings={setScanSettings}
          scanDeep={false}
          setScanDeep={vi.fn()}
          busyKey=""
          runAction={noopRunAction}
          setNotice={vi.fn()}
          onLaunch={vi.fn()}
          onImportCases={vi.fn()}
        />
      </ConfirmProvider>,
    );

    await waitFor(() => {
      expect(screen.getByText('OrderMapper.selectPlain')).toBeInTheDocument();
    });
  });

  it('ReposPage 回归：省略 discovered 不触发无限循环，且 Modal 4 批量设置空值「统一修改」拦截报错而非清空绑定', async () => {
    const user = userEvent.setup();
    const onSave = vi.fn().mockResolvedValue({ repos: [] });

    renderWithConfirm(
      <ReposPage
        repos={[
          {
            id: 'repo-1',
            name: 'order-svc',
            project: 'payments',
            path: '/opt/repos/order-svc',
            source: 'src-ora',
            target: 'src-gau',
          },
        ]}
        sources={[
          { id: 'src-ora', name: 'Oracle-SIT', role: 'source' },
          { id: 'src-gau', name: 'Gauss-SIT', role: 'target' },
        ]}
        presets={[]}
        caseOptions={[]}
        projectRoot=""
        setProjectRoot={vi.fn()}
        setDiscovered={vi.fn()}
        busyKey=""
        setNotice={vi.fn()}
        onSave={onSave}
        onDelete={vi.fn()}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByText('order-svc')).toBeInTheDocument();

    // Select repo and open Modal 4 (Batch Config)
    await user.click(
      screen.getByRole('checkbox', { name: '选择微服务 order-svc' }),
    );
    await user.click(
      screen.getByRole('button', { name: /批量设置项目 \/ 数据源/ }),
    );
    const batchDialog = screen.getByRole('dialog');

    // Switch project mode to 'set' with empty value -> blocked with validation error
    const projectGroup = within(batchDialog).getByRole('radiogroup', {
      name: '批量修改所属项目模式',
    });
    await user.click(within(projectGroup).getByRole('radio', { name: '统一修改' }));
    await user.click(
      within(batchDialog).getByRole('button', { name: /应用到 1 个微服务/ }),
    );
    expect(
      within(batchDialog).getByText(
        '请填写要统一修改的项目名称；如需清空请切换为「清空」模式。',
      ),
    ).toBeInTheDocument();
    expect(onSave).not.toHaveBeenCalled();

    // Switch project back to keep and source mode to 'set' without picking a source -> blocked
    await user.click(within(projectGroup).getByRole('radio', { name: '保持原值' }));
    const sourceGroup = within(batchDialog).getByRole('radiogroup', {
      name: '批量修改 Oracle 源库模式',
    });
    await user.click(within(sourceGroup).getByRole('radio', { name: '统一修改' }));
    await user.click(
      within(batchDialog).getByRole('button', { name: /应用到 1 个微服务/ }),
    );
    expect(
      within(batchDialog).getByText(
        '请选择要统一修改的 Oracle 源数据源；如需清空请切换为「清空」模式。',
      ),
    ).toBeInTheDocument();
    expect(onSave).not.toHaveBeenCalled();
  });
});
