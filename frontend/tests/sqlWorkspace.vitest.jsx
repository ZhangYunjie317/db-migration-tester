import React from 'react';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { it, expect, vi, beforeEach } from 'vitest';
import { api } from '../src/api/client';
import { copyTextSafe } from '../src/utils/clipboard';
import { Parameters, InlineRun, SoftBreakText } from '../src/components/SqlWorkspace';
import { ConfirmProvider } from '../src/components/ui';
import CasesPage, { CaseEditor } from '../src/pages/CasesPage';
import { casePayload, locateSqlError, mapperName } from '../src/utils/caseWorkspace';

vi.mock('../src/api/client', () => ({ api: vi.fn() }));
vi.mock('../src/utils/clipboard', () => ({ copyTextSafe: vi.fn() }));
const item = { id:'a', name:'查询', source:'s', target:'t', oldScript:'select id from t', newScript:'select id from t', updatedAt:'1' };
const draft = { ...item, baseVersion:'1', paramsText:'{"id":9223372036854775807}' };
const action = async (_,fn) => fn();
beforeEach(() => {
  api.mockReset();
  copyTextSafe.mockReset();
});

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

it('默认展示完整差异行，切换后仅显示变化字段，旧结果禁用复核，展开单元格支持复制', async () => {
  copyTextSafe.mockResolvedValueOnce(true).mockResolvedValueOnce(false);
  const data = {id:'r',status:'数据差异',alignment:{keys:'ID',pairs:[{a:0,b:0,fields:[1]}],diffs:1},
    oracle:{columns:[{name:'ID'},{name:'PRICE'}],rows:[[12,'LONG_VALUE_999']]},gauss:{rows:[[12,'LONG_VALUE_888']]}};
  render(<InlineRun summary={data} fresh={data} stale review={vi.fn()}/>);
  expect(screen.getByText('ID',{selector:'td'})).toBeInTheDocument();
  fireEvent.click(screen.getByText(/差异字段/));
  expect(screen.queryByText('ID',{selector:'td'})).toBeNull();
  expect(screen.getByText('PRICE')).toBeInTheDocument();
  expect(screen.getByText('确认通过').closest('button')).toBeDisabled();

  fireEvent.click(screen.getByText('LONG_VALUE_999'));
  const copyBtn = screen.getByRole('button', { name: '复制' });
  fireEvent.click(copyBtn);
  await waitFor(() => expect(copyTextSafe).toHaveBeenCalledWith('LONG_VALUE_999'));
  expect(screen.getByRole('status')).toHaveTextContent('已复制到剪贴板');

  fireEvent.click(screen.getByText('LONG_VALUE_888'));
  fireEvent.click(screen.getByRole('button', { name: '复制' }));
  await waitFor(() => expect(copyTextSafe).toHaveBeenCalledWith('LONG_VALUE_888'));
  expect(screen.getByRole('status')).toHaveTextContent('复制失败');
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

it('批量执行检测到已选草稿时阻断提示，绝不静默落库；未选草稿不阻断且取消弹窗不持久化', async () => {
  const save = vi.fn();
  const modal = vi.fn();
  const closeModal = vi.fn();
  const failure = vi.fn();
  api.mockResolvedValue({total:0,items:[]});
  const { rerender } = render(<ConfirmProvider><CasesPage
    casesPageData={{total:2,items:[item,{...item,id:'b',name:'另一条'}]}}
    selectedIds={new Set(['a'])} selectedId="a" setSelectedId={vi.fn()} casePage={0}
    sources={[]} apis={[]} busyKey="" cap={1} caseSearch="" caseFilter=""
    drafts={new Map([['a', draft],['b',draft]])} onSaveCase={save} openModal={modal} closeModal={closeModal}
    runAction={(_,fn) => fn().catch(failure)}/></ConfirmProvider>);
  fireEvent.click(screen.getByText('批量执行'));
  await waitFor(() => expect(failure).toHaveBeenCalledOnce());
  expect(failure.mock.calls[0][0].message).toContain('保存全部草稿');
  expect(save).not.toHaveBeenCalled();
  expect(modal).not.toHaveBeenCalled();

  // 未选中的用例存在草稿时，选中干净用例可正常打开弹窗，点击取消不调用保存
  rerender(<ConfirmProvider><CasesPage
    casesPageData={{total:2,items:[item,{...item,id:'b',name:'另一条'}]}}
    selectedIds={new Set(['a'])} selectedId="a" setSelectedId={vi.fn()} casePage={0}
    sources={[]} apis={[]} busyKey="" cap={1} caseSearch="" caseFilter=""
    drafts={new Map([['b',draft]])} onSaveCase={save} openModal={modal} closeModal={closeModal}
    runAction={(_,fn) => fn().catch(failure)}/></ConfirmProvider>);
  fireEvent.click(screen.getByText('批量执行'));
  await waitFor(() => expect(modal).toHaveBeenCalledOnce());
  expect(save).not.toHaveBeenCalled();
  const modalNode = modal.mock.calls[0][0];
  const { getByRole } = render(<ConfirmProvider>{modalNode}</ConfirmProvider>);
  fireEvent.click(getByRole('button', { name: '取消' }));
  expect(closeModal).toHaveBeenCalledOnce();
  expect(save).not.toHaveBeenCalled();
});

it('全限定类名按点号插入软断行 wbr 并提供完整 title', async () => {
  const fullName = 'com.bank.bill.BillQueryMapper.findActiveParticipants';
  const { container } = render(<SoftBreakText text={fullName} />);
  expect(container.textContent).toBe(fullName);
  expect(container.querySelectorAll('wbr')).toHaveLength(4);

  api.mockResolvedValue({total:0,items:[]});
  const longCase = { ...item, id: 'fq', name: fullName, path: 'com.bank.bill.BillQueryMapper.xml', service: 'bill-simulator-service' };
  const page = render(<ConfirmProvider><CasesPage
    casesPageData={{total:1,items:[longCase]}}
    selectedIds={new Set()} selectedId="fq" setSelectedId={vi.fn()} casePage={0}
    sources={[]} apis={[]} busyKey="" cap={1} caseSearch="" caseFilter=""
    drafts={new Map()} onSaveCase={vi.fn()} openModal={vi.fn()}
    runAction={action}/></ConfirmProvider>);
  await waitFor(() => expect(api).toHaveBeenCalledWith('cases/query', expect.objectContaining({ filter: 'fail' })));
  const entryBtn = page.container.querySelector('.sql-entry > button[title]');
  expect(entryBtn).toHaveAttribute('title', fullName);
  expect(entryBtn.querySelectorAll('wbr').length).toBeGreaterThanOrEqual(4);
});
