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
