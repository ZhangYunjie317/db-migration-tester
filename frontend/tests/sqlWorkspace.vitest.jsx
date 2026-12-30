import React from 'react';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { it, expect, vi, beforeEach } from 'vitest';
import { api } from '../src/api/client';
import { Parameters, InlineRun } from '../src/components/SqlWorkspace';
import { ConfirmProvider } from '../src/components/ui';
import CasesPage, { CaseEditor } from '../src/pages/CasesPage';
import { casePayload, locateSqlError, mapperName } from '../src/utils/caseWorkspace';

vi.mock('../src/api/client', () => ({ api: vi.fn() }));
const item = { id:'a', name:'查询', source:'s', target:'t', oldScript:'select id from t', newScript:'select id from t', updatedAt:'1' };
const draft = { ...item, baseVersion:'1', paramsText:'{"id":9223372036854775807}' };
const action = async (_,fn) => fn();
beforeEach(() => { api.mockReset(); });

it('保存草稿保留版本与精度，防止将最近结果写入用例', () => {
  const data = casePayload({...item,lastRun:{id:'r'}}, draft, draft);
  expect(JSON.stringify(data.params)).toContain('9223372036854775807');
  expect(data.lastRun).toBeUndefined();
  expect(() => casePayload({...item,updatedAt:'2'}, draft, draft)).toThrow(/更新/);
  expect(mapperName({path:'mapper/OrderMapper.xml'})).toBe('OrderMapper.xml');
});

it('参数切换表单后修改布尔值，保留其他数字的精度', () => {
  const update = vi.fn();
  render(<Parameters value='{"id":9223372036854775807,"flag":true}' update={update}/>);
  fireEvent.click(screen.getByText('表单'));
  fireEvent.change(screen.getByLabelText('flag'), {target:{value:'false'}});
  expect(update.mock.calls[0][0]).toContain('9223372036854775807');
  expect(update.mock.calls[0][0]).toContain('"flag": false');
});

it('报错定位仅命中对应库的唯一字段', () => {
  const run = {status:'迁移后 SQL 执行失败',error:'column "id" does not exist'};
  expect(locateSqlError(run,item)).toEqual({side:'newScript',start:7,length:2});
  expect(locateSqlError(run,{newScript:'select id, id from t'})).toBeNull();
});

it('默认展示完整差异行，切换后仅显示变化字段，旧结果禁用复核', () => {
  const data = {id:'r',status:'数据差异',alignment:{keys:'ID',pairs:[{a:0,b:0,fields:[1]}],diffs:1},
    oracle:{columns:[{name:'ID'},{name:'PRICE'}],rows:[[12,9]]},gauss:{rows:[[12,8]]}};
  render(<InlineRun summary={data} fresh={data} stale review={vi.fn()}/>);
  expect(screen.getByText('ID',{selector:'td'})).toBeInTheDocument();
  fireEvent.click(screen.getByText(/差异字段/));
  expect(screen.queryByText('ID',{selector:'td'})).toBeNull();
  expect(screen.getByText('PRICE')).toBeInTheDocument();
  expect(screen.getByText('确认通过').closest('button')).toBeDisabled();
});

it('单条保存完成后才发起执行', async () => {
  let finish;
  const save = vi.fn(() => new Promise(resolve => {finish=resolve;}));
  api.mockResolvedValue({id:'r', status:'执行通过'});
  render(<ConfirmProvider><CaseEditor caseItem={item} draft={draft} busyKey="" sources={[]} apis={[]}
    onSaveCase={save} onAfterRun={vi.fn()} runAction={action}/></ConfirmProvider>);
  fireEvent.click(screen.getByText('保存并执行'));
  expect(save).toHaveBeenCalledOnce();
  expect(api).not.toHaveBeenCalled();
  finish();
  await waitFor(() => expect(api).toHaveBeenCalledWith('run',expect.objectContaining({id:'a',commit:false})));
});

it('批量只保存已选草稿，失败时中断预检', async () => {
  const save = vi.fn().mockRejectedValue(new Error('版本冲突'));
  const modal = vi.fn();
  const failure = vi.fn();
  api.mockResolvedValue({total:0,items:[]});
  render(<ConfirmProvider><CasesPage casesPageData={{total:2,items:[item,{...item,id:'b'}]}}
    selectedIds={new Set(['a'])} selectedId="a" setSelectedId={vi.fn()} casePage={0}
    sources={[]} apis={[]} busyKey="" cap={1} caseSearch="" caseFilter=""
    drafts={new Map([['a', draft],['b',draft]])} onSaveCase={save} openModal={modal}
    runAction={(_,fn) => fn().catch(failure)}/></ConfirmProvider>);
  fireEvent.click(screen.getByText('批量执行'));
  await waitFor(() => expect(failure).toHaveBeenCalledOnce());
  expect(save).toHaveBeenCalledOnce();
  expect(save.mock.calls[0][0].id).toBe('a');
  expect(modal).not.toHaveBeenCalled();
});
