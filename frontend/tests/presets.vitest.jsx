import React from 'react';
import { expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import PresetsPage from '../src/pages/PresetsPage';
import { impact, scopesFor, fromParams, validate } from '../src/utils/presetModel';
import { parseExact } from '../src/utils/jsonExact';

const repos = ['order','pay'].map(name=>({id:name,name,project:'shop'}));
const presets = [
  {id:'g',scope:'global',params:{limit:20}},
  {id:'r',scope:'repo:order',params:{limit:10, listId:'001', flag:'Y'}},
];
function setup() {
  localStorage.clear();
  const user=userEvent.setup(), save=vi.fn();
  render(<PresetsPage repos={repos} presets={presets} runAction={(_,fn)=>fn()} onSave={save}/>);
  return {user,save, click:name=>user.click(screen.getByRole('button',{name}))};
}

it('筛选后全选只删除可见本级参数，列出恢复值，取消和确认都不直接持久化', async()=>{
  const {click,user,save}=setup();
  await click(/order/);
  await user.type(screen.getByLabelText('搜索参数名'),'li');
  await user.click(screen.getByLabelText('全选本级参数'));
  await click('删除（2）');
  const modal=within(screen.getByRole('dialog'));
  expect(modal.getByText('limit')).toBeVisible();
  expect(modal.getByText(/恢复继承.*20/)).toBeVisible();
  expect(modal.getByText('listId')).toBeVisible();
  expect(modal.queryByText('flag')).toBeNull();
  await click('取消');
  await click('删除（2）');
  await click('确认删除');
  expect(save).not.toHaveBeenCalled();
  await click(/pay/);
  await click(/order/);
  await user.keyboard('{Control>}s{/Control}');
  await waitFor(()=>expect(save).toHaveBeenCalledWith('presets',{id:'r',scope:'repo:order',params:{flag:'Y'}}));
});

it('新参数在末尾聚焦，整数错误阻止保存，公共配置预览排除已有覆盖的服务', async()=>{
  const {click,user,save}=setup();
  await click(/添加参数/);
  const field=screen.getAllByLabelText('参数名').at(-1);
  await waitFor(()=>expect(field).toHaveFocus());
  await user.type(field,'extra');
  await user.selectOptions(screen.getAllByLabelText('类型')[1],'整数');
  expect(screen.getByRole('alert')).toHaveTextContent('请填写整数');
  await user.type(screen.getAllByLabelText('参数值')[1],'1');
  await user.type(screen.getAllByLabelText('参数值')[0],'0');
  await click('保存配置');
  expect(screen.getAllByText(/影响范围/)[0]).toHaveTextContent('shop / pay');
  expect(screen.getAllByText(/影响范围/)[0]).not.toHaveTextContent('order');
  expect(save).not.toHaveBeenCalled();
  await click('确认保存');
  expect(save).toHaveBeenCalledTimes(1);
});

it('复制同名参数默认保留目标值，选中覆盖后写入目标草稿',async()=>{
  const {click,user,save}=setup();
  await click(/order/);
  await user.click(screen.getByLabelText('选择 limit'));
  await click('批量复制');
  await user.click(screen.getByText('shop / pay'));
  expect(screen.getByRole('button',{name:'加入草稿'})).toBeDisabled();
  await user.click(screen.getByText('覆盖'));
  await click('加入草稿');
  await click(/pay/);
  expect(screen.getByLabelText('参数值')).toHaveValue('10');
  expect(save).not.toHaveBeenCalled();
});

it('嵌套合并只提示有效值变化，并保留大整数与小数精度',()=>{
  const lookup=id=>({'global':{x:{a:1,b:2}},'repo:order':{x:{a:3}}}[id]||{});
  expect(impact(new Map([['global',{x:{a:2,b:2}}]]),scopesFor(repos,[]),lookup)[0].affected).toEqual(['shop / pay']);
  const data=parseExact('{"id":12345678901234567890,"price":1.2300000000000001}');
  expect(JSON.stringify(validate(fromParams(data)).params)).toBe(JSON.stringify(data));
});

it('同范围的历史配置按后端顺序继承，编辑保留对应记录 ID',async()=>{
  localStorage.clear();
  const user=userEvent.setup(),save=vi.fn();
  render(<PresetsPage repos={repos} presets={[...presets,{id:'z',scope:'repo:order',params:{limit:30}}]}
    runAction={(_,fn)=>fn()} onSave={save}/>);
  await user.click(screen.getByRole('button',{name:/order 1 项/}));
  expect(screen.getByText('listId')).toBeVisible();
  expect(screen.getByLabelText('参数值')).toHaveValue('30');
  await user.click(screen.getByRole('button',{name:/order · 记录 1 3 项/}));
  await user.keyboard('{Control>}s{/Control}');
  await waitFor(()=>expect(save).toHaveBeenCalledWith('presets',presets[1]));
});

it('多级自定义 scope 正确继承项目、仓库与同服务级参数，左树清晰区分层级和类型徽标', async () => {
  localStorage.clear();
  const user = userEvent.setup();
  const billRepos = [{ id: 'r-bill', name: 'bill-simulator-service', project: 'billing' }];
  const billPresets = [
    { id: 'p-g', scope: 'global', params: { env: 'sit' } },
    { id: 'p-p', scope: 'project:billing', params: { tenant: 'T1' } },
    { id: 'p-r', scope: 'repo:r-bill', params: { region: 'cn' } },
    { id: 'p-s', scope: 'bill-simulator-service', params: { billType: 'NORMAL', minAmount: 100, participantCode: 'P001' } },
    { id: 'p-m', scope: 'bill-simulator-service:BillQueryMapper', params: { pageSize: 50 } },
  ];

  const scopes = scopesFor(billRepos, billPresets);
  expect(scopes.get('bill-simulator-service').chain).toEqual([
    'global', 'project:billing', 'repo:r-bill', 'bill-simulator-service',
  ]);
  expect(scopes.get('bill-simulator-service:BillQueryMapper').chain).toEqual([
    'global', 'project:billing', 'repo:r-bill', 'bill-simulator-service', 'bill-simulator-service:BillQueryMapper',
  ]);
  expect(scopesFor([], billPresets.slice(3)).get('bill-simulator-service:BillQueryMapper').chain).toEqual([
    'global', 'bill-simulator-service', 'bill-simulator-service:BillQueryMapper',
  ]);

  const { container } = render(
    <PresetsPage repos={billRepos} presets={billPresets} runAction={(_, fn) => fn()} onSave={vi.fn()} />,
  );
  const tree = within(screen.getByRole('region', { name: '配置范围' }));
  expect(tree.getByText('服务 / Mapper 级预设')).toBeVisible();

  const repoBtn = tree.getByRole('button', { name: /仓库 bill-simulator-service 1 项/ });
  expect(repoBtn).toHaveClass('pr-scope-child');
  const serviceBtn = tree.getByRole('button', { name: /服务 bill-simulator-service 3 项/ });
  expect(serviceBtn).not.toHaveClass('pr-scope-child');
  const mapperBtn = tree.getByRole('button', { name: /Mapper bill-simulator-service:\s*BillQueryMapper 1 项/ });
  expect(mapperBtn).toHaveClass('pr-scope-child');

  await user.click(mapperBtn);
  expect(screen.getByText('billType')).toBeVisible();
  expect(screen.getByText('minAmount')).toBeVisible();
  expect(screen.getByText('participantCode')).toBeVisible();
  expect(screen.getByText('region')).toBeVisible();
  expect(screen.getByText('tenant')).toBeVisible();
  expect(screen.getByText('env')).toBeVisible();

  const actions = container.querySelector('.pr-editor-actions');
  expect(actions).toHaveClass('ml-auto', 'flex', 'items-center', 'gap-2', 'shrink-0');
  expect(within(actions).getByRole('button', { name: '保存配置' })).toBeVisible();
});

it('改回已保存基线自动清除脏状态，支持放弃修改并为脏态禁用删除提供提示', async () => {
  localStorage.clear();
  const user = userEvent.setup();
  const setNotice = vi.fn();
  render(
    <PresetsPage
      repos={repos}
      presets={presets}
      runAction={(_, fn) => fn()}
      setNotice={setNotice}
      onSave={vi.fn()}
      onDelete={vi.fn()}
    />,
  );
  await user.click(screen.getByRole('button', { name: /全局默认/ }));
  const valueInput = screen.getByLabelText('参数值');
  const deleteBtn = screen.getByRole('button', { name: '删除整条配置' });
  expect(deleteBtn).toBeEnabled();
  expect(screen.queryByRole('button', { name: '放弃修改' })).toBeNull();

  // 修改参数值进入脏态
  await user.clear(valueInput);
  await user.type(valueInput, '99');
  expect(screen.getByText('● 未保存')).toBeVisible();
  expect(screen.getByRole('button', { name: '放弃修改' })).toBeVisible();
  expect(deleteBtn).toBeDisabled();
  expect(deleteBtn).toHaveAttribute('title', expect.stringContaining('未保存修改'));

  // 改回原值 20 自动恢复干净态
  await user.clear(valueInput);
  await user.type(valueInput, '20');
  expect(screen.queryByText('● 未保存')).toBeNull();
  expect(screen.queryByRole('button', { name: '放弃修改' })).toBeNull();
  expect(deleteBtn).toBeEnabled();

  // 再次修改并通过「放弃修改」还原
  await user.clear(valueInput);
  await user.type(valueInput, '77');
  expect(screen.getByText('● 未保存')).toBeVisible();
  await user.click(screen.getByRole('button', { name: '放弃修改' }));
  const dialog = within(screen.getByRole('dialog'));
  await user.click(dialog.getByRole('button', { name: '放弃修改' }));
  expect(screen.getByLabelText('参数值')).toHaveValue('20');
  expect(screen.queryByText('● 未保存')).toBeNull();
  expect(deleteBtn).toBeEnabled();
  expect(setNotice).toHaveBeenCalledWith('已放弃当前范围的未保存修改', 'info');
});
