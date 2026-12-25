// Reader-oriented views of the same ledger. HTML is self-contained and needs no JS or CDN.
import { readFileSync } from 'node:fs';
import { blocks, dir, sections, tx, sample, reads, live } from './workbench-baseline.mjs';
const design = 'workbench-task-redesign.md';
const link = s => s.replaceAll('](#', ']('+design+'#');
const code = value => '```json\n'+JSON.stringify(value,null,2)+'\n```';
const notice = '> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本]('+design+')。';
const page = (title,...parts) => ['# '+title,notice,...parts].join('\n\n')+'\n';
const brief = t => link(sections['tx'+t.id].split('<details>')[0]).replace(/^#### /,'### ');
const briefAll = transactions => transactions.map(brief).join('\n');
const full = t => link(sections['tx'+t.id]).replace(/^#### /,'### ');
const rel = (label,id) => '['+label+']('+design+'#tx'+id+')';
const snapshot = (t, key, prev) => {
  const w = t.writes.findLast(w=>w.table===key);
  return w ? w.after : prev;
};
let taskRow, stepRow;
const timeline = tx.slice(0,16).map(t=>{
  taskRow=snapshot(t,'fin_ex_wb_task_t',taskRow);
  stepRow=t.writes.findLast(w=>w.table==='fin_ex_wb_task_step_t' && w.after.step_id==='s1')?.after ?? stepRow;
  return '| '+[rel(t.id,t.id),t.title, taskRow ? 'V'+taskRow.task_version+' / F'+taskRow.last_feed_seq : '尚无任务',
    String(stepRow?.last_output_seq??0),String(t.writes.length)].join(' | ')+' |';
}).join('\n');
const summaryTable='| 事务 | 发生了什么 | 已提交任务水位 | s1 水位 | 写行数 |\n|---|---|---|---:|---:|\n'+timeline;
const overview = '林会计负责十一月月结，周复核参与。示例应用 finance 登记在 demo。产品指定 close-lead 为初始主责，先规划，再并行核差 s1 和备款 s2。周只在本轮等待中办理在途款；财务产品给出 J17，Agent 才回报工作台。交接给 recon-agent 后由 B 收口。';
const branch = '事务 16、17 是另一份 CHAT 来源任务。绑定真实原会话、投递 START Run 均不改主线的 V8/F10、s1 S7。个人追问、产品回执、退订或停止聊天也不构成任务状态迁移。';
const reading = '从请求到展示：Agent 提交原批 → 服务端按 taskId 定位任务，校验新批次的业务指派并提交状态或输出 → 返回该批原始 ACK → 按成员授权回放。任务 topic 用 feedSeq；步骤 topic 用该步 outputSeq；操作的输入帧号按 operationId 单独计数。';
const flow = page('月结数据流：从建单到登记 J17',overview,reading,summaryTable,
  '下列为月结主线的入参、回执、可见事件及本例涉及的 13 张表。收卡时尚无绑定会话，且主线未上报分组摘要，因此两张私聊回答关联表均不写入。示例采用原有步骤状态回调，逐卡办理记录另见[回执协议](workbench-task-redesign.md#human-card-receipt)。[JSON](monthly-close-example.json) 和[离线 HTML](agent-task-dataflow.html)使用同一账本。',
  ...tx.slice(0,16).map(full), '## 私聊与原对话旁路',branch,...tx.slice(16).map(full),
  '## 前端读取与续传',link(sections.read),link(sections['human-confirmations']),link(sections.confirm),link(sections.live),link(sections.projection),link(sections.retraction));
const walk = page('月结逐笔核对',overview,summaryTable,
  '## 如何对账','先从建单 ACK 找 taskId。01 的 V1/F1 是不可变回执；即使整单已完成，同租户同应用同键同内容重发也不读最新状态伪造回执。02 的 TASK 输出占 F2、F3；03 四个变化只占 V2/F4。04–06 虽然有 6 个输入帧（含心跳），仅产出 S1 至 S5，不占用任务 feed。',
  '07 的状态批进入 wait-1。未收到匹配卡的成员只见待人工。08 仅开周自己的会话；09 由产品办理，工作台写零行。10 报告恢复后禁用本轮入口。11 换 operationId 从输入帧 1 开始，仍接着同一步输出 S6、S7。',
  '12 交接后指派代数从 1 到 2。14 完成两步并不完成整单；15 显式上报才是 V8/F10、s1 S7、s2 S0。',branch,
  '[全量数据流](agent-task-dataflow.md) · [字段字典](monthly-close-fields.md) · [逐行机器样本](monthly-close-example.json)');
const agent = page('产品与领域 Agent 接入手册','[Agent Swagger](../../openapi/workbench-agent-v1.json) · [总 Swagger](../../openapi/workbench-tasks-v1.json) · [月结样本](monthly-close-example.json)',
  link(sections.write),link(sections['human-card-receipt']),link(sections['step-result-url']),link(sections['inline-human-confirmations']),link(sections.projection),link(sections['chat-card-answer']), '## 月结写入：每一批的原请求和回执',briefAll(tx.filter(t=>t.endpoint.startsWith('POST /v1/internal/'))),
  '## 从真实聊天接收控制',branch,link(sections.confirm),link(sections['control-report']),brief(tx[17]),
  '下游只接受服务端构造的业务上下文，不能依赖自然语言或用户 metadata 授权。START 的目标投递报文：',
  code(tx[17].relatedChatExamples[0]),'CHAT 建单成功后回原 Run 展示的输入与公开输出：',
  ...tx[16].relatedChatExamples.map(code),link(sections.acceptance));
// The frontend handbook owns its narrative; refresh only its named wire examples.
const frontendExamples = new Map(Object.entries({
  ...reads, multipleCards: blocks(sections['human-confirmations'])[0], executorChange: sample.executorPage,
  start: tx[17].request, started: tx[17].response,
  terminate: sample.confirmedRuns[0], delete: sample.confirmedRuns[1], retraction: sample.retraction[0],
  lastStepCompleted: tx[14].events[0], taskCompleted: tx[15].events[0],
  ...Object.fromEntries(live.map((frame, i) => ['ws' + i, frame])),
  ...Object.fromEntries(tx.slice(0,16).flatMap(t => t.events)
    .filter(e => e.details.event.kind === 'STEP_OUTPUT').map(e => ['step' + e.offset, e])),
}));
const frontend = readFileSync(new URL('workbench-frontend-integration.md', dir), 'utf8')
  .replace(/^(<!-- wire: (\w+) -->)\n```json\n[\s\S]*?^```$/gm, (_, marker, key) => {
    if (!frontendExamples.has(key)) throw new Error('Unknown frontend wire example: ' + key);
    return marker + '\n' + code(frontendExamples.get(key));
  });
const fields = page('月结字段字典：15 张工作台表','主表 39 列，步骤 22 列。逐表给出键、列、可空性、默认行为和写入时点。待办与分组摘要分别关联私聊消息。',
  link(sections.tables),'[原始 67 项字段说明](workbench-task-fields.md) · [需求逐项映射]('+design+'#mapping)');
const lifecycle = page('工作台任务生命周期',link(sections.model),'## 同一笔账里的三种结束',
  '06 的 message.completed 只结束 op-check，s1 仍 RUNNING。12 的 step.updated 才结束 s1。14 已有两个 COMPLETED 步骤，整单仍 RUNNING；15 的 task.updated 才结束整单。终止必须经过责任人确认的 Run，Agent 回报后封存开放操作，不能伪造正常尾帧。',
  summaryTable,branch,'[逐行账本]('+design+'#ledger) · [失败恢复]('+design+'#acceptance)');
const esc = s => String(s).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;');
const pre = o => '<pre>'+esc(JSON.stringify(o,null,2))+'</pre>';
function htmlTx(t) {
  return '<article id="tx'+t.id+'"><h3>'+esc(t.id+' · '+t.title)+'</h3><p>'+esc(t.caller)+' · <code>'+esc(t.endpoint)+'</code></p>'+
    '<h4>请求</h4>'+pre(t.request)+'<h4>回执 · '+esc(t.result)+'</h4>'+pre(t.response)+'<h4>提交后的授权事件</h4>'+
    (t.events.length?t.events.map(pre).join(''):'<p>无工作台推送。</p>')+
    '<details><summary>完整数据库行（'+t.writes.length+' 项写入）</summary>'+t.writes.map(w=>'<h4>'+esc(w.operation+' '+w.table)+'</h4>'+
      (w.before?'<p>变化列：'+esc(w.changed.join(', '))+'</p><p>提交前：</p>'+pre(w.before):'')+'<p>提交后：</p>'+pre(w.after)).join('')+'</details>'+
    (t.relatedChatExamples?'<h4>关联聊天报文</h4>'+t.relatedChatExamples.map(pre).join(''):'')+'</article>';
}
const html = '<!doctype html>\n<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>月结逐笔数据流</title>'+
  '<style>body{font:16px/1.65 system-ui,sans-serif;color:#202a31;max-width:68rem;margin:auto;padding:1.2rem}h1,h2,h3{line-height:1.35}article{border-top:1px solid #aebcb8;padding:1rem 0}a,summary{color:#005a68}summary{cursor:pointer}pre{overflow:auto;background:#f3f6f5;padding:1rem;font-size:.88rem}code{overflow-wrap:anywhere}nav a{display:inline-block;padding:.2rem .45rem}</style><body>'+
  '<h1>月结账差 1,200 元：逐笔数据流</h1><p>'+esc(overview)+'</p><p>主线用步骤状态回调推进。工作台共 15 表，主表 39 列、步骤 22 列。主线收于 V8/F10，s1 S7、s2 S0。</p>'+
  '<p><a href="monthly-close-example.json">机器样本</a> · <a href="workbench-task-redesign.md">完整设计</a></p><nav aria-label="事务">'+tx.map(t=>'<a href="#tx'+t.id+'">'+t.id+'</a>').join('')+'</nav>'+
  '<h2>月结主线</h2>'+tx.slice(0,16).map(htmlTx).join('')+'<h2>独立 CHAT 分支</h2><p>'+esc(branch)+'</p>'+tx.slice(16).map(htmlTx).join('')+
  '<h2>读快照与订阅</h2>'+Object.entries(reads).map(([name,data])=>'<details><summary>'+esc(name)+'</summary>'+pre(data)+'</details>').join('')+
  '<h3>任务与步骤使用不同游标</h3>'+live.map(pre).join('')+
  '<p>隐藏卡片只给该步骤原 offset 的刷新提示。丢弃旧入口，重读含 humanConfirmations 的授权快照，再从快照游标续订。SSE 的 id 等于 WS offset；同一范围不同时消费两种传输。</p>'+
  '<h2>撤卡旁路（不计入主线）</h2>'+pre(sample.alternatives.remove)+sample.retraction.map(pre).join('')+
  '<h2>确认后通过 Runs 提交</h2>'+sample.confirmedRuns.map(pre).join('')+'</body></html>\n';
export const manuals = {'agent-task-dataflow.md':flow,'agent-task-dataflow.html':html,'monthly-close-fields.md':fields,
  'monthly-close-walkthrough.md':walk,'task-lifecycle.md':lifecycle,'workbench-agent-integration.md':agent,
  'workbench-frontend-integration.md':frontend,'monthly-close-example.json':JSON.stringify(sample,null,2)+'\n'};
