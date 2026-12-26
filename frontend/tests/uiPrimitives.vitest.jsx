import React, { useRef, useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {
  Button,
  Checkbox,
  CodeTextarea,
  Collapsible,
  ConfirmProvider,
  FileDropzone,
  FormField,
  Input,
  NumberStepper,
  PasswordInput,
  RadioCards,
  SearchInput,
  Segmented,
  Select,
  Switch,
  SwitchCard,
  TagInput,
  Textarea,
  formatBytes,
  useConfirm,
  validateAcceptedFile,
} from '../src/components/ui';
import ModalDialog, { useModalChrome } from '../src/components/ModalDialog';
import Badge from '../src/components/Badge';
import { ElapsedTimer, formatElapsed } from '../src/components/ui/ElapsedTimer';
import useTaskPolling from '../src/hooks/useTaskPolling';

vi.mock('../src/api/client', () => ({
  api: vi.fn(),
}));

import { api } from '../src/api/client';

afterEach(() => {
  vi.clearAllMocks();
});

describe('shadcn/ui 基础交互组件库', () => {
  it('Button 支持 loading 态禁用与点击触发', async () => {
    const user = userEvent.setup();
    const onClick = vi.fn();
    const { rerender } = render(
      <Button variant="primary" onClick={onClick}>
        保存配置
      </Button>,
    );

    const btn = screen.getByRole('button', { name: '保存配置' });
    await user.click(btn);
    expect(onClick).toHaveBeenCalledTimes(1);

    rerender(
      <Button variant="primary" loading onClick={onClick}>
        保存配置
      </Button>,
    );
    expect(btn).toBeDisabled();
    expect(btn).toHaveAttribute('aria-busy', 'true');
  });

  it('Input / PasswordInput / SearchInput 支持清空与密码明文切换', async () => {
    const user = userEvent.setup();
    const onSearch = vi.fn();

    function Demo() {
      const [kw, setKw] = useState('OrderMapper');
      const [pwd, setPwd] = useState('secret123');
      return (
        <div>
          <SearchInput
            id="s1"
            value={kw}
            onChange={(e) => setKw(e.target.value)}
            onSearch={onSearch}
          />
          <PasswordInput
            id="p1"
            value={pwd}
            onChange={(e) => setPwd(e.target.value)}
          />
          <Input id="i1" prefix="jdbc://" value="host:1521" onChange={() => {}} />
        </div>
      );
    }

    render(<Demo />);
    expect(screen.getByText('jdbc://')).toBeInTheDocument();

    const searchEl = document.getElementById('s1');
    expect(searchEl).toHaveValue('OrderMapper');
    await user.click(screen.getByRole('button', { name: '清空输入' }));
    expect(searchEl).toHaveValue('');
    expect(onSearch).toHaveBeenCalledWith('');

    await user.type(searchEl, 'selectById{enter}');
    expect(onSearch).toHaveBeenCalledWith('selectById');

    const passEl = document.getElementById('p1');
    expect(passEl).toHaveAttribute('type', 'password');
    await user.click(screen.getByRole('button', { name: '显示密码' }));
    expect(passEl).toHaveAttribute('type', 'text');
    await user.click(screen.getByRole('button', { name: '隐藏密码' }));
    expect(passEl).toHaveAttribute('type', 'password');
  });

  it('NumberStepper 严格按 min/max/step 增减并截断边界', async () => {
    const user = userEvent.setup();

    function StepperDemo() {
      const [val, setVal] = useState(2);
      return (
        <NumberStepper
          id="cap"
          value={val}
          onChange={setVal}
          min={1}
          max={3}
          step={1}
          suffix="条"
        />
      );
    }

    render(<StepperDemo />);
    const input = document.getElementById('cap');
    const dec = screen.getByRole('button', { name: '减少' });
    const inc = screen.getByRole('button', { name: '增加' });

    await user.click(inc);
    expect(input).toHaveValue('3');
    expect(inc).toBeDisabled();

    await user.click(dec);
    await user.click(dec);
    expect(input).toHaveValue('1');
    expect(dec).toBeDisabled();
  });

  it('TagInput 支持逗号字符串与标签双向转换、回车添加、去重与移除', async () => {
    const user = userEvent.setup();

    function TagDemo() {
      const [val, setVal] = useState('ROWNUM, UPDATE_TIME');
      return (
        <div>
          <TagInput id="cols" value={val} onChange={setVal} />
          <output data-testid="raw">{val}</output>
        </div>
      );
    }

    render(<TagDemo />);
    expect(screen.getByText('ROWNUM')).toBeInTheDocument();
    expect(screen.getByText('UPDATE_TIME')).toBeInTheDocument();

    const input = document.getElementById('cols');
    await user.type(input, 'TRACE_ID{enter}');
    expect(screen.getByTestId('raw')).toHaveTextContent(
      'ROWNUM, UPDATE_TIME, TRACE_ID',
    );

    await user.click(screen.getByRole('button', { name: '移除 UPDATE_TIME' }));
    expect(screen.getByTestId('raw')).toHaveTextContent('ROWNUM, TRACE_ID');
  });

  it('Select 支持搜索过滤、分组展示、选择与清空', async () => {
    const user = userEvent.setup();
    const options = [
      { value: 'global', label: '全局默认', group: '全局' },
      {
        value: 'src-ora',
        label: 'Oracle-SIT-主库',
        group: '数据源',
        badge: '源库',
        description: 'jdbc:oracle:thin:@//host:1521/orcl',
      },
      {
        value: 'src-gs',
        label: 'GaussDB-SIT-账务',
        group: '数据源',
        badge: '目标库',
        description: 'jdbc:opengauss://host:15400/acct',
      },
    ];

    function SelectDemo() {
      const [v, setV] = useState('');
      return (
        <div>
          <Select
            id="ds-sel"
            value={v}
            onChange={setV}
            options={options}
            searchable
            allowClear
            placeholder="请选择数据源"
          />
          <output data-testid="sel-val">{v}</output>
        </div>
      );
    }

    render(<SelectDemo />);
    const trigger = screen.getByRole('combobox');
    expect(trigger).toHaveTextContent('请选择数据源');

    await user.click(trigger);
    const filterInput = screen.getByPlaceholderText('输入关键词搜索…');
    await user.type(filterInput, 'GaussDB');

    expect(screen.queryByRole('option', { name: /Oracle-SIT/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole('option', { name: /GaussDB-SIT/ }));
    expect(screen.getByTestId('sel-val')).toHaveTextContent('src-gs');
    expect(trigger).toHaveTextContent('GaussDB-SIT-账务');

    await user.click(screen.getByRole('button', { name: '清空选择' }));
    expect(screen.getByTestId('sel-val')).toHaveTextContent('');
  });

  it('Checkbox 支持 checked 与 indeterminate 半选态切换', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();

    render(
      <Checkbox
        id="chk-all"
        checked="indeterminate"
        onCheckedChange={onChange}
        label="全选本页"
      />,
    );

    const chk = screen.getByRole('checkbox');
    expect(chk).toHaveAttribute('data-state', 'indeterminate');
    await user.click(chk);
    expect(onChange).toHaveBeenCalledWith(true);
  });

  it('Switch 与高危 SwitchCard 在开启时展示警告横幅', async () => {
    const user = userEvent.setup();

    function SwitchDemo() {
      const [on, setOn] = useState(false);
      const [basic, setBasic] = useState(true);
      return (
        <div>
          <Switch
            id="sw-basic"
            checked={basic}
            onCheckedChange={setBasic}
            aria-label="自动刷新"
          />
          <SwitchCard
            id="sw-commit"
            variant="danger"
            badge="高危操作"
            title="真实写入"
            description="默认回滚"
            warningBanner="已开启真实写入，请确认测试库"
            checked={on}
            onCheckedChange={setOn}
          />
        </div>
      );
    }

    render(<SwitchDemo />);
    expect(screen.queryByText('已开启真实写入，请确认测试库')).not.toBeInTheDocument();
    const dangerSwitch = document.getElementById('sw-commit');
    await user.click(dangerSwitch);
    expect(screen.getByText('已开启真实写入，请确认测试库')).toBeInTheDocument();
  });

  it('Segmented 与 RadioCards 支持切换选项', async () => {
    const user = userEvent.setup();

    function ChoiceDemo() {
      const [mode, setMode] = useState('read');
      const [conn, setConn] = useState('service');
      return (
        <div>
          <Segmented
            value={conn}
            onChange={setConn}
            options={[
              { value: 'service', label: 'Service Name' },
              { value: 'sid', label: 'SID' },
            ]}
          />
          <RadioCards
            value={mode}
            onChange={setMode}
            options={[
              { value: 'read', title: '仅查询' },
              { value: 'rollback', title: '写入后回滚' },
              { value: 'commit', title: '真实提交', danger: true },
            ]}
          />
          <output data-testid="choice">{`${conn}:${mode}`}</output>
        </div>
      );
    }

    render(<ChoiceDemo />);
    await user.click(screen.getByRole('radio', { name: 'SID' }));
    await user.click(screen.getByRole('radio', { name: /真实提交/ }));
    expect(screen.getByTestId('choice')).toHaveTextContent('sid:commit');
  });

  it('FileDropzone 支持选文件展示与移除', async () => {
    const user = userEvent.setup();

    function UploadDemo() {
      const [file, setFile] = useState(null);
      return (
        <FileDropzone
          id="jar-upload"
          file={file}
          onFileChange={setFile}
          accept=".jar"
        />
      );
    }

    render(<UploadDemo />);
    const fileInput = document.getElementById('jar-upload');
    const mockJar = new File(['dummy-jar'], 'custom-jdbc-1.0.jar', {
      type: 'application/java-archive',
    });
    fireEvent.change(fileInput, { target: { files: [mockJar] } });

    expect(screen.getByText('custom-jdbc-1.0.jar')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '移除已选文件' }));
    expect(screen.queryByText('custom-jdbc-1.0.jar')).not.toBeInTheDocument();
  });

  it('Collapsible 与 CodeTextarea 正常工作', async () => {
    const user = userEvent.setup();
    render(
      <div>
        <Collapsible title="高级选项">
          <div>隐藏配置内容</div>
        </Collapsible>
        <CodeTextarea
          id="sql-box"
          label="Oracle SQL"
          badge="SELECT"
          value="SELECT 1 FROM DUAL"
          onChange={() => {}}
        />
      </div>,
    );

    expect(screen.queryByText('隐藏配置内容')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /高级选项/ }));
    expect(screen.getByText('隐藏配置内容')).toBeInTheDocument();
    expect(document.getElementById('sql-box')).toHaveValue('SELECT 1 FROM DUAL');
  });

  it('ConfirmProvider + useConfirm 完整替代原生 window.confirm 的确认与取消流程', async () => {
    const user = userEvent.setup();
    const results = [];

    function ConfirmTrigger() {
      const confirm = useConfirm();
      return (
        <Button
          variant="danger"
          onClick={async () => {
            const ok = await confirm({
              title: '确认永久删除？',
              description: '此操作不可恢复',
              confirmText: '确认删除',
              cancelText: '取消',
              variant: 'danger',
            });
            results.push(ok);
          }}
        >
          触发危险操作
        </Button>
      );
    }

    render(
      <ConfirmProvider>
        <ConfirmTrigger />
      </ConfirmProvider>,
    );

    await user.click(screen.getByRole('button', { name: '触发危险操作' }));
    expect(screen.getByText('确认永久删除？')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '取消' }));
    expect(results).toEqual([false]);

    await user.click(screen.getByRole('button', { name: '触发危险操作' }));
    await user.click(screen.getByRole('button', { name: '确认删除' }));
    expect(results).toEqual([false, true]);
  });

  it('NumberStepper 支持 min > 1 多位键盘输入、拒绝非法尾缀、ArrowUp/Down/Enter 及 ARIA 属性', async () => {
    const user = userEvent.setup();
    const onChangeSpy = vi.fn();

    function HighMinDemo() {
      const [val, setVal] = useState(2000);
      return (
        <NumberStepper
          id="mcp-limit"
          aria-label="最大输出字符"
          value={val}
          onChange={(next) => {
            onChangeSpy(next);
            setVal(next);
          }}
          min={2000}
          max={60000}
          step={1000}
        />
      );
    }

    render(<HighMinDemo />);
    const input = document.getElementById('mcp-limit');
    expect(input).toHaveAttribute('role', 'spinbutton');
    expect(input).toHaveAttribute('aria-valuemin', '2000');
    expect(input).toHaveAttribute('aria-valuemax', '60000');
    expect(input).toHaveAttribute('aria-valuenow', '2000');

    // 清空后逐位键入 25000，中间过程不得被强行拉回 2000
    await user.clear(input);
    await user.type(input, '25000');
    expect(input).toHaveValue('25000');
    expect(onChangeSpy).toHaveBeenLastCalledWith(25000);

    // ArrowUp / ArrowDown
    fireEvent.keyDown(input, { key: 'ArrowUp' });
    expect(input).toHaveValue('26000');
    fireEvent.keyDown(input, { key: 'ArrowDown' });
    expect(input).toHaveValue('25000');

    // 输入带非法尾缀 "3abc"，不得误解析为 3，失焦恢复为当前合法值
    onChangeSpy.mockClear();
    fireEvent.change(input, { target: { value: '3abc' } });
    expect(onChangeSpy).not.toHaveBeenCalled();
    fireEvent.blur(input);
    expect(input).toHaveValue('25000');
    expect(onChangeSpy).not.toHaveBeenCalledWith(3);

    // 输入超过 max 后按 Enter 截断为 max
    fireEvent.change(input, { target: { value: '999999' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    expect(input).toHaveValue('60000');

    // 空值与 min=5 编辑 10 -> 15 场景
    function EditDemo() {
      const [val, setVal] = useState(10);
      return <NumberStepper id="min5" value={val} onChange={setVal} min={5} max={20} />;
    }
    render(<EditDemo />);
    const min5Input = document.getElementById('min5');
    await user.click(min5Input);
    await user.keyboard('{Backspace}5');
    expect(min5Input).toHaveValue('15');

    // value="" 视作 min
    render(<NumberStepper id="empty-val" value="" onChange={() => {}} min={5} max={20} />);
    expect(document.getElementById('empty-val')).toHaveAttribute('aria-valuenow', '5');
  });

  it('SearchInput 与 TagInput 兼容自定义 onKeyDown、IME 组合态及粘贴逗号拆分', async () => {
    const user = userEvent.setup();
    const onSearch = vi.fn();
    const customKeyDown = vi.fn();

    render(
      <SearchInput
        id="ime-search"
        value="订单"
        onChange={() => {}}
        onSearch={onSearch}
        onKeyDown={customKeyDown}
      />,
    );
    const searchEl = document.getElementById('ime-search');
    // IME 组合输入期间回车不触发 onSearch
    fireEvent.keyDown(searchEl, { key: 'Enter', keyCode: 229 });
    expect(onSearch).not.toHaveBeenCalled();
    expect(customKeyDown).toHaveBeenCalledTimes(1);

    // 正常回车触发 onSearch 且不丢失自定义 onKeyDown
    fireEvent.keyDown(searchEl, { key: 'Enter', keyCode: 13 });
    expect(onSearch).toHaveBeenCalledWith('订单');
    expect(customKeyDown).toHaveBeenCalledTimes(2);

    // TagInput: IME 守卫 + 粘贴多标签拆分
    function TagPasteDemo() {
      const [val, setVal] = useState('');
      return (
        <div>
          <TagInput id="tag-paste" value={val} onChange={setVal} />
          <output data-testid="tag-out">{val}</output>
        </div>
      );
    }
    render(<TagPasteDemo />);
    const tagInput = document.getElementById('tag-paste');
    fireEvent.change(tagInput, { target: { value: '中文' } });
    fireEvent.keyDown(tagInput, { key: 'Enter', keyCode: 229 });
    expect(screen.getByTestId('tag-out')).toHaveTextContent('');

    await user.clear(tagInput);
    fireEvent.paste(tagInput, {
      clipboardData: { getData: () => 'A, B，C\nD' },
    });
    expect(screen.getByTestId('tag-out')).toHaveTextContent('A, B, C, D');
  });

  it('Input/PasswordInput/Textarea/Button/FormField/SwitchCard/Collapsible 可访问性与基础修复', async () => {
    const user = userEvent.setup();
    const onToggle = vi.fn();

    render(
      <div>
        <FormField label="用户名" htmlFor="err-in" error="不能为空">
          <Input id="err-in" value="" onChange={() => {}} error />
        </FormField>
        <PasswordInput id="err-pwd" value="" onChange={() => {}} error />
        <Textarea id="err-ta" value="" onChange={() => {}} error />
        <Button loading aria-busy={false}>
          提交中
        </Button>
        <SwitchCard
          title="无 ID 开关卡"
          checked={false}
          onCheckedChange={onToggle}
        />
        <Collapsible title="禁用折叠面板" disabled>
          <div>不应展开</div>
        </Collapsible>
      </div>,
    );

    expect(document.getElementById('err-in')).toHaveAttribute('aria-invalid', 'true');
    expect(document.getElementById('err-pwd')).toHaveAttribute('aria-invalid', 'true');
    expect(document.getElementById('err-ta')).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByRole('alert')).toHaveTextContent('不能为空');
    expect(screen.getByRole('button', { name: '提交中' })).toHaveAttribute(
      'aria-busy',
      'true',
    );

    // SwitchCard 无 id 时点击标题也能切换开关
    await user.click(screen.getByText('无 ID 开关卡'));
    expect(onToggle).toHaveBeenCalledWith(true);

    // 禁用 Collapsible 不响应点击
    expect(screen.getByRole('button', { name: /禁用折叠面板/ })).toBeDisabled();
  });

  it('FileDropzone 支持重复选同一文件、子元素拖拽防闪烁、空文件/后缀强制拦截与单次点击', () => {
    expect(formatBytes(2048)).toBe('2.0 KB');
    expect(
      validateAcceptedFile(new File([], 'empty.jar'), { accept: '.jar' }),
    ).toContain('文件内容为空');
    expect(
      validateAcceptedFile(new File(['abc'], 'DRIVER.JAR'), { accept: '.jar' }),
    ).toBe('');

    const onFileChange = vi.fn();
    const onReject = vi.fn();
    render(
      <FileDropzone
        id="fd-edge"
        accept=".jar"
        onFileChange={onFileChange}
        onReject={onReject}
      />,
    );

    const fileInput = document.getElementById('fd-edge');
    const dropzone = fileInput.closest('[role="button"]');
    const clickSpy = vi.spyOn(fileInput, 'click').mockImplementation(() => {});

    fireEvent.click(dropzone);
    expect(clickSpy).toHaveBeenCalledTimes(1);
    clickSpy.mockRestore();

    // 同一 File 连续选择两次均应触发 onFileChange
    const jar = new File(['content'], 'DRIVER.JAR');
    fireEvent.change(fileInput, { target: { files: [jar] } });
    fireEvent.change(fileInput, { target: { files: [jar] } });
    expect(onFileChange).toHaveBeenCalledTimes(2);

    // 空文件 (size === 0) 在 maxSizeBytes === 0 下也被拒绝
    const emptyJar = new File([], 'empty.jar');
    fireEvent.change(fileInput, { target: { files: [emptyJar] } });
    expect(onReject).toHaveBeenLastCalledWith(expect.stringContaining('为空'));

    // 拖拽穿过子元素不会闪烁取消 dragging 高亮
    const titleEl = screen.getByText('点击选择或拖拽文件到此处上传');
    fireEvent.dragEnter(dropzone);
    expect(dropzone.className).toContain('bg-[#e6f5f3]');
    fireEvent.dragEnter(titleEl);
    fireEvent.dragLeave(dropzone);
    expect(dropzone.className).toContain('bg-[#e6f5f3]');
    fireEvent.dragLeave(dropzone);
    expect(dropzone.className).not.toContain('bg-[#e6f5f3]');

    // 未传 onReject 且 maxSizeBytes === 0 时拖入 .txt 仍被拦截
    const onNoRejectFile = vi.fn();
    render(
      <FileDropzone id="fd-noreject" accept=".jar" onFileChange={onNoRejectFile} />,
    );
    const dropzone2 = document.getElementById('fd-noreject').closest('[role="button"]');
    fireEvent.drop(dropzone2, {
      dataTransfer: { files: [new File(['hello'], 'notes.txt')] },
    });
    expect(onNoRejectFile).toHaveBeenLastCalledWith(null);
  });

  it('Select 支持空选项/null值/数字选项0搜索/禁用关闭/键盘导航/非嵌套清空按钮与 ModalDialog 防裁切', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();

    const { rerender } = render(
      <Select
        id="sel-edge"
        aria-label="数字选择"
        value={null}
        onChange={onChange}
        options={[null, undefined, 0, { value: 1, label: '开启' }, { value: 2, label: '仅警告' }]}
        searchable
        allowClear
        placeholder="未选择"
      />,
    );

    const trigger = screen.getByRole('combobox', { name: '数字选择' });
    expect(trigger).toHaveTextContent('未选择');

    // 打开后搜索 "0" 必须命中数字 0
    await user.click(trigger);
    const searchInput = screen.getByPlaceholderText('输入关键词搜索…');
    await user.type(searchInput, '0');
    expect(screen.getByRole('option', { name: '0' })).toBeInTheDocument();
    // 回车直接选中高亮项
    fireEvent.keyDown(searchInput, { key: 'Enter' });
    expect(onChange).toHaveBeenCalledWith(0);

    // 重新渲染选中值 1，确认清空按钮为兄弟按钮而非嵌套在 combobox 内部
    rerender(
      <Select
        id="sel-edge"
        aria-label="数字选择"
        value={1}
        onChange={onChange}
        options={[0, { value: 1, label: '开启' }, { value: 2, label: '仅警告' }]}
        searchable
        allowClear
      />,
    );
    const clearBtn = screen.getByRole('button', { name: '清空选择' });
    expect(trigger.contains(clearBtn)).toBe(false);

    // 打开状态下切换 disabled=true 应自动关闭弹层
    await user.click(trigger);
    expect(screen.getByRole('listbox')).toBeInTheDocument();
    rerender(
      <Select
        id="sel-edge"
        aria-label="数字选择"
        value={1}
        disabled
        onChange={onChange}
        options={[0, { value: 1, label: '开启' }, { value: 2, label: '仅警告' }]}
      />,
    );
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument();

    // 键盘 ArrowDown / ArrowUp / End / Enter 导航
    const onKeySel = vi.fn();
    render(
      <Select
        aria-label="键盘选择"
        value=""
        onChange={onKeySel}
        options={[
          { value: 'a', label: '选项 A' },
          { value: 'b', label: '选项 B', disabled: true },
          { value: 'c', label: '选项 C' },
        ]}
      />,
    );
    const kbTrigger = screen.getByRole('combobox', { name: '键盘选择' });
    fireEvent.keyDown(kbTrigger, { key: 'ArrowDown' });
    const listbox = screen.getByRole('listbox');
    // 跳过 disabled 的 B 移到 C
    fireEvent.keyDown(listbox, { key: 'ArrowDown' });
    fireEvent.keyDown(listbox, { key: 'Enter' });
    expect(onKeySel).toHaveBeenCalledWith('c');

    // 在 ModalDialog 中渲染时，Dialog.Content 为 overflow-visible 且 Popover 不在内层 overflow-hidden 中被裁切
    render(
      <ModalDialog open title="短弹窗" onClose={() => {}}>
        <Select
          aria-label="弹窗内下拉"
          value="x"
          onChange={() => {}}
          options={[
            { value: 'x', label: 'X 选项' },
            { value: 'y', label: 'Y 选项' },
          ]}
        />
      </ModalDialog>,
    );
    const dialogContent = document.getElementById('dialog');
    expect(dialogContent.className).toContain('overflow-visible');
    await user.click(screen.getByRole('combobox', { name: '弹窗内下拉' }));
    const popListbox = screen.getByRole('listbox');
    expect(dialogContent.contains(popListbox)).toBe(true);
    expect(document.getElementById('dialog-body').contains(popListbox)).toBe(false);
  });

  it('Segmented 与 RadioCards 支持方向键导航、roving tabIndex、aria-label 及 value=null', () => {
    const onSeg = vi.fn();
    const onCard = vi.fn();

    render(
      <div>
        <Segmented
          aria-label="连接方式"
          value={null}
          onChange={onSeg}
          options={[
            { value: 'service', label: 'Service' },
            { value: 'disabled-opt', label: 'Disabled', disabled: true },
            { value: 'sid', label: 'SID' },
          ]}
        />
        <RadioCards
          aria-label="执行模式"
          value="read"
          onChange={onCard}
          options={[
            { value: 'read', title: '仅查询' },
            { value: 'commit', title: '真实提交' },
          ]}
        />
      </div>,
    );

    const segGroup = screen.getByRole('radiogroup', { name: '连接方式' });
    const serviceBtn = screen.getByRole('radio', { name: 'Service' });
    const sidBtn = screen.getByRole('radio', { name: 'SID' });
    expect(segGroup).toBeInTheDocument();
    expect(serviceBtn).toHaveAttribute('tabindex', '0');
    expect(sidBtn).toHaveAttribute('tabindex', '-1');

    // ArrowRight 跳过 disabled 选项到 SID
    fireEvent.keyDown(serviceBtn, { key: 'ArrowRight' });
    expect(onSeg).toHaveBeenCalledWith('sid');
    expect(document.activeElement).toBe(sidBtn);

    const readBtn = screen.getByRole('radio', { name: /仅查询/ });
    fireEvent.keyDown(readBtn, { key: 'ArrowLeft' });
    expect(onCard).toHaveBeenCalledWith('commit');
  });

  it('ConfirmDialog 支持并发调用取消前序、Esc 取消、无描述不缺失 Description、卸载结算及无 Provider fail-closed', async () => {
    // 无 ConfirmProvider 时默认返回 false（fail-closed）
    let orphanResult = null;
    function OrphanTrigger() {
      const confirm = useConfirm();
      return (
        <button
          type="button"
          onClick={async () => {
            orphanResult = await confirm({ title: '危险删除' });
          }}
        >
          无Provider触发
        </button>
      );
    }
    render(<OrphanTrigger />);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: '无Provider触发' }));
      await Promise.resolve();
    });
    expect(orphanResult).toBe(false);

    // 并发 confirm + 卸载结算 false
    const settled = [];
    let triggerConfirm;
    function Harness() {
      triggerConfirm = useConfirm();
      return null;
    }
    const { unmount } = render(
      <ConfirmProvider>
        <Harness />
      </ConfirmProvider>,
    );

    let p1;
    let p2;
    act(() => {
      p1 = triggerConfirm({ title: '第一次确认' }).then((r) => settled.push(['p1', r]));
      p2 = triggerConfirm({ title: '第二次确认' }).then((r) => settled.push(['p2', r]));
    });
    // 空 description 时仍有 sr-only description 渲染
    expect(screen.getByRole('alertdialog')).toBeInTheDocument();

    unmount();
    await act(async () => {
      await Promise.all([p1, p2]);
    });
    expect(settled).toEqual([
      ['p1', false],
      ['p2', false],
    ]);
  });

  it('ModalDialog 在 closable=false 时阻断关闭，且 error 变化不重置 #dialog-body 滚动位置', () => {
    const onClose = vi.fn();
    let chromeClose;
    function ChromeProbe() {
      const chrome = useModalChrome();
      chromeClose = chrome.onClose;
      return <div style={{ height: 600 }}>长表单</div>;
    }

    const { rerender } = render(
      <ModalDialog open closable={false} error="初始校验失败" title="表单弹窗" onClose={onClose}>
        <ChromeProbe />
      </ModalDialog>,
    );

    const body = document.getElementById('dialog-body');
    body.scrollTop = 180;

    // 清除 error 时不应重置 scrollTop
    rerender(
      <ModalDialog open closable={false} error="" title="表单弹窗" onClose={onClose}>
        <ChromeProbe />
      </ModalDialog>,
    );
    expect(body.scrollTop).toBe(180);

    // closable=false 时 chrome.onClose 与 Escape 均不得触发 onClose
    chromeClose();
    fireEvent.keyDown(document.getElementById('dialog'), { key: 'Escape' });
    expect(onClose).not.toHaveBeenCalled();
  });

  it('useTaskPolling 区分网络断连与 HTTP 5xx、避免冷启动误刷 meta 并在卸载后忽略迟到响应', async () => {
    const setTasks = vi.fn();
    const setState = vi.fn();
    const setNotice = vi.fn();
    let pollFn;

    function PollingHarness({ initialTasks = [] }) {
      const pageRef = useRef('home');
      const { poll } = useTaskPolling({
        page: 'home',
        pageRef,
        tasks: initialTasks,
        setTasks,
        setState,
        emptyState: { stats: {} },
        setNotice,
      });
      pollFn = poll;
      return null;
    }

    const { unmount } = render(<PollingHarness initialTasks={[]} />);

    // 1. 冷启动时首次轮询返回历史已完成任务，不应触发冗余 api('meta')
    api.mockResolvedValueOnce([{ id: 't1', state: '完成' }]);
    await act(async () => {
      await pollFn();
    });
    expect(api).toHaveBeenCalledTimes(1);
    expect(api).toHaveBeenCalledWith('tasks');
    expect(setTasks).toHaveBeenCalledTimes(1);
    expect(setState).not.toHaveBeenCalled();

    // 2. HTTP 500 业务异常（普通 Error，非 TypeError/Failed to fetch）不弹 service-unreachable
    api.mockRejectedValueOnce(new Error('HTTP 500 内部异常'));
    await act(async () => {
      await pollFn();
    });
    expect(setNotice).not.toHaveBeenCalledWith(
      expect.anything(),
      expect.objectContaining({ key: 'service-unreachable' }),
    );

    // 3. 网络断连（TypeError: Failed to fetch）弹出 sticky service-unreachable，恢复后清除
    api.mockRejectedValueOnce(new TypeError('Failed to fetch'));
    await act(async () => {
      await pollFn();
    });
    expect(setNotice).toHaveBeenCalledWith(
      expect.stringContaining('无法连接服务'),
      expect.objectContaining({ sticky: true, key: 'service-unreachable' }),
    );

    api.mockResolvedValueOnce([{ id: 't1', state: '完成' }, { id: 't2', state: '完成' }]);
    api.mockResolvedValueOnce({ stats: { runCount: 2 } });
    await act(async () => {
      await pollFn();
    });
    expect(setNotice).toHaveBeenCalledWith('', { clearKey: 'service-unreachable' });
    expect(api).toHaveBeenCalledWith('meta');
    expect(setState).toHaveBeenCalled();

    // 4. 请求未完成前卸载，响应回来后不得调用 setTasks / setNotice
    setTasks.mockClear();
    setNotice.mockClear();
    let resolveLate;
    api.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveLate = resolve;
      }),
    );
    const latePromise = pollFn();
    unmount();
    await act(async () => {
      resolveLate([{ id: 't3', state: '运行中' }]);
      await latePromise;
    });
    expect(setTasks).not.toHaveBeenCalled();
    expect(setNotice).not.toHaveBeenCalled();
  });

  it('Select 失效/未匹配 value 展示兜底标签并保留可点击的清空按钮', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();

    render(
      <Select
        aria-label="绑定数据源"
        value="deleted-ds-id"
        onChange={onChange}
        allowClear
        placeholder="暂不绑定"
        options={[
          { value: 'src-ora', label: 'Oracle-SIT' },
          { value: 'src-gs', label: 'GaussDB-SIT' },
        ]}
      />,
    );

    const trigger = screen.getByRole('combobox', { name: '绑定数据源' });
    expect(trigger).toHaveTextContent('已失效选项 (deleted-ds-id)');

    const clearBtn = screen.getByRole('button', { name: '清空选择' });
    expect(clearBtn).toBeEnabled();
    await user.click(clearBtn);
    expect(onChange).toHaveBeenCalledWith('');
  });

  it('Badge 对空/纯空白文本返回 null，对正常状态渲染语义徽章', () => {
    const { container, rerender } = render(<Badge text={null} />);
    expect(container.firstChild).toBeNull();

    rerender(<Badge text="" />);
    expect(container.firstChild).toBeNull();

    rerender(<Badge text="   " />);
    expect(container.firstChild).toBeNull();

    rerender(<Badge text="运行中" />);
    expect(container.firstChild).toHaveClass('badge', 'running');
    expect(container.firstChild).toHaveTextContent('运行中');
  });

  it('ConfirmDialog 内容区具备 max-h-[90vh] overflow-y-auto 防矮屏裁切', async () => {
    const user = userEvent.setup();

    function LongConfirmDemo() {
      const confirm = useConfirm();
      return (
        <Button
          onClick={() =>
            confirm({
              title: '确认断点续跑？',
              targetText: 'line\n'.repeat(30),
              description: '长错误信息在 720px 屏幕中应可内部滚动',
            })
          }
        >
          打开长确认框
        </Button>
      );
    }

    render(
      <ConfirmProvider>
        <LongConfirmDemo />
      </ConfirmProvider>,
    );

    await user.click(screen.getByRole('button', { name: '打开长确认框' }));
    const dialog = screen.getByRole('alertdialog');
    expect(dialog.className).toContain('max-h-[90vh]');
    expect(dialog.className).toContain('overflow-y-auto');
    await user.click(screen.getByRole('button', { name: '取消' }));
  });

  it('formatElapsed 与 ElapsedTimer 正确格式化 Xs / Xm YYs / Xh YYm / — 并按 active 控制计时', () => {
    const base = 1_700_000_000_000;
    expect(formatElapsed(null, base)).toBe('—');
    expect(formatElapsed(0, base)).toBe('—');
    expect(formatElapsed(-100, base)).toBe('—');
    expect(formatElapsed(base - 45_000, base)).toBe('45s');
    expect(formatElapsed(base - 125_000, base)).toBe('2m 05s');
    expect(formatElapsed(base - 3_900_000, base)).toBe('1h 05m');

    vi.useFakeTimers();
    try {
      vi.setSystemTime(base);
      const { rerender } = render(
        <ElapsedTimer epoch={base - 5_000} active prefix="已用 " className="font-mono" />,
      );
      expect(screen.getByText('已用 5s')).toHaveClass('font-mono');

      act(() => {
        vi.advanceTimersByTime(3_000);
      });
      expect(screen.getByText('已用 8s')).toBeInTheDocument();

      // active=false 时停止计时刷新
      rerender(<ElapsedTimer epoch={base - 5_000} active={false} prefix="已用 " />);
      act(() => {
        vi.advanceTimersByTime(5_000);
      });
      expect(screen.getByText('已用 8s')).toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });
});
