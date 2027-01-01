import React from 'react';
import fs from 'node:fs';
import path from 'node:path';
import { beforeEach, expect, it, vi } from 'vitest';
import { render, screen, waitFor, fireEvent } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import ApisPage from '../src/pages/ApisPage';
import { api } from '../src/api/client';

vi.mock('../src/api/client',()=>({api:vi.fn()}));
beforeEach(()=>{localStorage.clear();api.mockReset()});

const items=['订单详情','支付状态'].map((name,i)=>({
  id:'a'+i,caseId:'s'+i,name,method:'POST',path:'/v1/'+i,oracleBase:'https://old.example',
  gaussBase:'https://new.example',body:'{}',headers:{},ignore:'',
}));
const result={id:'run1',caseId:'a0',status:'响应差异',oracle:{code:200},gauss:{code:200},
  comparison:{fieldDiffs:['$status','data.amount','data.items[0].ts','traceId'].map(path=>({path,oracle:'1',gauss:'2'}))}};

function setup(props={}) {
  const user=userEvent.setup(),onSave=vi.fn(),onRefresh=vi.fn();
  const view=render(<ApisPage apis={items} caseOptions={[{id:'s0',service:'订单服务'},{id:'s1',service:'支付服务'}]}
    runAction={(_,fn)=>fn()} setNotice={vi.fn()} onRefresh={onRefresh} onSave={onSave} {...props}/>);
  return {user,onSave,view,click:name=>user.click(screen.getByRole('button',{name}))};
}

it('公共地址收起后保留摘要，批量预览实际 URL，单端执行不使用公共地址',async()=>{
  api.mockResolvedValueOnce({id:'one',caseId:'a0',status:'等待另一环境',oracle:{code:200}})
    .mockResolvedValueOnce({total:2,diff:1,results:[result]});
  const {user,click}=setup();
  fireEvent.change(screen.getByLabelText('迁移后 · GaussDB'),{target:{value:'https://test.example/'}});
  fireEvent.change(screen.getByLabelText('公共请求头 JSON'),{target:{value:'{"X-Tenant":"01"}'}});
  await click(/收起/);
  expect(screen.getByText(/迁移后已覆盖/)).toHaveTextContent('公共请求头 1 项');
  await user.hover(screen.getByRole('button',{name:'单端执行'}));
  await click('只执行 Oracle');
  expect(api).toHaveBeenCalledWith('apiRun',{id:'a0',side:'oracle'});
  await click('全选');
  await click(/批量执行（2）/);
  expect(screen.getByText(/https:\/\/test.example\/v1\/1/)).toHaveTextContent('公共覆盖');
  expect(api).toHaveBeenCalledTimes(1);
  await click('确认执行两端');
  expect(api).toHaveBeenLastCalledWith('apiBatchRun',{ids:['a0','a1'],side:'',oracleBase:'',
    gaussBase:'https://test.example/',headers:{'X-Tenant':'01'}});
  expect(await screen.findByText('data.amount')).toBeVisible();
});

it('全选排除 HTTP 状态，选择多个字段写入独立草稿，切换后可保存',async()=>{
  api.mockResolvedValue(result);
  const {click,user,onSave}=setup({latest:{a0:{id:'run1',status:'响应差异'}}});
  await screen.findByText('traceId');
  expect(screen.getByLabelText('选择字段 $status')).toBeDisabled();
  await user.click(screen.getByLabelText('全选差异字段'));
  await user.click(screen.getByLabelText('选择字段 data.amount'));
  await click('加入忽略字段（2）');
  expect(onSave).not.toHaveBeenCalled();
  await click(/支付状态/);
  expect(screen.getByText(/忽略字段 · 0/)).toBeVisible();
  await click(/订单详情/);
  expect(screen.getByText(/忽略字段 · 2/)).toBeVisible();
  expect(screen.getByRole('button',{name:'执行两端'})).toBeDisabled();
  await user.keyboard('{Control>}s{/Control}');
  await waitFor(()=>expect(onSave).toHaveBeenCalledWith('apis',{...items[0],ignore:'data.items[0].ts, traceId'}));
});

it('分组和异常筛选保留勾选，批量执行遇到未保存的请求必须先核对',async()=>{
  api.mockResolvedValue(result);
  const {click,user,onSave}=setup({latest:{a0:{id:'run1',status:'响应差异'}}});
  await click('全选');
  await user.selectOptions(screen.getByLabelText('分组方式'),'1');
  await click('仅异常');
  expect(screen.queryByText('支付状态')).toBeNull();
  fireEvent.change(screen.getByLabelText('请求体'),{target:{value:'{"id":"001"}'}});
  await click('批量执行（2）');
  expect(screen.getByRole('button',{name:'确认执行两端'})).toBeDisabled();
  await click('保存所选草稿');
  expect(onSave).toHaveBeenCalledWith('apis',{...items[0],body:'{"id":"001"}'});
  expect(api).not.toHaveBeenCalledWith('apiBatchRun',expect.anything());
});

it('从 SQL 页打开关联接口时定位到目标服务，并揭开折叠组',async()=>{
  localStorage.setItem('http.fold',JSON.stringify(['0:支付服务']));
  setup({focusRequest:{id:'a1'}});
  expect(screen.getByLabelText('请求路径')).toHaveValue('/v1/1');
  expect(screen.getByRole('button',{name:/支付状态/})).toHaveAttribute('aria-pressed','true');
});

it('草稿蓝点使用不换行拼接防孤立折行，且新增接口成功后自动选中新建项',async()=>{
  const onEditApi=vi.fn();
  const baseProps={
    caseOptions:[{id:'s0',service:'订单服务'},{id:'s1',service:'支付服务'},{id:'s2',service:'账单服务'}],
    runAction:(_,fn)=>fn(),
    setNotice:vi.fn(),
    onRefresh:vi.fn(),
    onSave:vi.fn(),
    onEditApi,
  };
  const {user,view}=setup(baseProps);

  // 编辑当前接口触发草稿蓝点，验证使用 \u00A0● 与 whitespace-nowrap
  fireEvent.change(screen.getByLabelText('请求体'),{target:{value:'{"draft":true}'}});
  const dot=screen.getByLabelText('有草稿');
  expect(dot).toHaveClass('whitespace-nowrap');
  expect(dot.textContent).toBe('\u00A0●');

  // 点击新增接口并传入新接口列表，自动选中新建项
  await user.click(screen.getByRole('button',{name:/新增接口用例/}));
  expect(onEditApi).toHaveBeenCalledWith('',{});
  const created={
    id:'a2',caseId:'s2',name:'账单核对',method:'GET',path:'/v1/bill',
    oracleBase:'https://old.example',gaussBase:'https://new.example',body:'',headers:{},ignore:'',
  };
  view.rerender(<ApisPage apis={[...items,created]} {...baseProps}/>);
  expect(screen.getByLabelText('请求路径')).toHaveValue('/v1/bill');
  expect(screen.getByRole('button',{name:/账单核对/})).toHaveAttribute('aria-pressed','true');
});

it('响应内容预览使用 parseExact 自动美化单行 JSON 并保留大整数精度，非 JSON 原样展示',async()=>{
  const bigRun={
    id:'run-big',
    caseId:'a0',
    status:'响应差异',
    oracle:{code:200,ms:12,body:'{"snowflakeId":9007199254740993123,"amount":123.4500}'},
    gauss:{code:502,ms:18,body:'<html>502 Bad Gateway</html>'},
    comparison:{fieldDiffs:[]},
  };
  api.mockResolvedValue(bigRun);
  const {user}=setup({latest:{a0:{id:'run-big',status:'响应差异'}}});
  const summary=await screen.findByText('查看本次响应内容');
  await user.click(summary);
  const pre=summary.closest('details').querySelector('pre');
  expect(pre.textContent).toContain('"snowflakeId": 9007199254740993123');
  expect(pre.textContent).toContain('"amount": 123.4500');
  expect(pre.textContent).toContain('"body": "<html>502 Bad Gateway</html>"');
});

it('apis.css 使用 var(--mono)、统一主色调、minmax(0,...) 与 <640px 降级规则',()=>{
  const css=fs.readFileSync(path.resolve(__dirname,'../src/styles/apis.css'),'utf8');
  expect(css).not.toContain('Consolas');
  expect(css).toContain('var(--mono)');
  expect(css).toContain('minmax(0,');
  expect(css).toContain('max-width:640px');
  expect(css).toContain('var(--accent,#2563eb)');
});
