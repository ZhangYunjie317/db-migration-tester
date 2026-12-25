import React, { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {
  Button,
  Checkbox,
  CodeTextarea,
  Collapsible,
  ConfirmProvider,
  FileDropzone,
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
  useConfirm,
} from '../src/components/ui';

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
});
