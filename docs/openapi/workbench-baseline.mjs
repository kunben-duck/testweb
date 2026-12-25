// Extract the examples from the reviewed design. Do not infer examples from production data.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

export const dir = new URL('../architecture/workbench/', import.meta.url);
const design = readFileSync(new URL('workbench-task-redesign.md', dir), 'utf8');
const anchors = [...design.matchAll(/^<a id="([^"]+)"><\/a>$/gm)];
export const sections = Object.fromEntries(anchors.map((m, i) =>
  [m[1], design.slice(m.index + m[0].length, anchors[i + 1]?.index).trim()]));
export const blocks = s => [...s.matchAll(/^```json\n([\s\S]*?)^```$/gm)].map(m => JSON.parse(m[1]));

const [remove, removeAck, move, moveAck, heartbeat, heartbeatAck, groupSummary, groupSummaryAck] = blocks(sections.write);

function transaction(id) {
  const source = sections['tx' + id];
  const [publicText, details = ''] = source.split('<details>');
  const [request, response, ...events] = blocks(publicText);
  const [rows, appendix = ''] = details.split('</details>');
  const writes = [...rows.matchAll(/^\*\*(INSERT|UPDATE) · `(\w+)`\*\*([^\n]*)\n([\s\S]*?)(?=^\*\*(?:INSERT|UPDATE) · |$(?![\s\S]))/gm)]
    .map(([, operation, table, columns, body]) => {
      const images = blocks(body);
      assert.equal(images.length, operation === 'INSERT' ? 1 : 2, id + ': ' + table);
      const after = images.at(-1);
      if (operation === 'INSERT') return { operation, table, after };
      const changed = [...columns.matchAll(/`(\w+)`/g)].map(m => m[1]);
      const before = images[0];
      assert.deepEqual(changed.sort(), Object.keys(after).filter(k =>
        JSON.stringify(before[k]) !== JSON.stringify(after[k])).sort(), id + ': changed ' + table);
      return { operation, table, changed, before, after };
    });
  if (rows) assert.equal(writes.length, Number(rows.match(/数据库行（(\d+) 项/)[1]));
  const contract = publicText.match(/^\*\*([^\n]+?)\*\* · `([^`]+)`/m);
  assert.ok(request && response && contract);
  return { id, title: source.split('\n')[0].split(' · ')[1], caller: contract[1], endpoint: contract[2],
    result: publicText.match(/事务提交后的回执 · (.+?)：/)[1], request, response, events, writes,
    ...(blocks(appendix).length ? { relatedChatExamples: blocks(appendix) } : {}) };
}

export const tx = Array.from({ length: 18 }, (_, i) => transaction(String(i).padStart(2, '0')));
const tableSections = [...sections.tables.matchAll(/^### 5\.\d+ (\w+) · ([^\n]+)\n([\s\S]*?)(?=^### |$(?![\s\S]))/gm)];
const tables = Object.fromEntries(tableSections.map(([, name, label, body]) =>
  [name, { label, primaryKey:body.match(/：PK ([^；]+)/)[1].replace(/[() ]/g,'').split(','),
    columns: [...body.matchAll(/^\| `(\w+)` \|/gm)].map(m => m[1]) }]));
assert.equal(Object.keys(tables).length, 14);
assert.equal(tables.fin_ex_wb_task_group_t.columns.length, 8);
assert.equal(tables.fin_ex_wb_task_t.columns.length, 39);
assert.equal(tables.fin_ex_wb_task_step_t.columns.length, 22);
const rows = new Map();
for (const t of tx) for (const w of t.writes) {
  const { columns, primaryKey } = tables[w.table];
  for (const row of [w.before, w.after].filter(Boolean))
    assert.deepEqual(Object.keys(row).sort(), [...columns].sort(), t.id + ': ' + w.table);
  const key = JSON.stringify([w.table, ...primaryKey.map(k => w.after[k])]);
  assert.deepEqual(rows.get(key), w.before, t.id + ': previous image ' + key);
  rows.set(key, w.after);
}

// The stored notice and the published envelope are the same public projection, not the input batch.
for (const t of tx.filter(t => t.request.kind === 'STATE_CHANGE')) {
  const expected = t.request.changes.map(({type, data}) => {
    const step = type.startsWith('step.');
    const objectId = step ? data.stepId : type.startsWith('group.') ? data.groupId : tx[1].response.taskId;
    const visible = Object.fromEntries(Object.entries(data).filter(([k]) =>
      ['groupId','title','sortOrder','status','summary'].includes(k)));
    const n = {type, objectId};
    if (Object.keys(visible).length) n.data = visible;
    if (!n.data || Object.keys(data).some(k => k !== 'stepId' && !Object.hasOwn(visible,k))) n.refresh = true;
    const w = step && t.writes.find(w => w.table === 'fin_ex_wb_task_step_t' && w.after.step_id === objectId);
    if (w && data.status === 'WAITING_HUMAN' && w.before?.status !== data.status) n.data.waitEventId = t.request.eventId;
    if (w?.before && ['step.upsert','step.updated'].includes(type)) {
      const ids = row => new Set(row.executing_agents_json.map(e => e.id));
      const prev = ids(w.before), next = ids(w.after);
      if (prev.size !== next.size || [...prev].some(id => !next.has(id))
          || w.before.executor_assignment_version !== w.after.executor_assignment_version) n.executorsChanged = true;
    }
    return n;
  });
  assert.deepEqual(t.events[0].details.event.changes, expected, t.id + ': public notice');
  assert.deepEqual(t.writes.find(w => w.table === 'fin_ex_wb_task_event_t').after.changes_json, expected, t.id + ': stored notice');
}
export const [executorPage] = blocks(sections.projection);
assert.deepEqual(executorPage.items, tx[13].events);

const [list, detail, taskProcess, stepProcess, completedStepProcess, stepProcessWithResult, events, logs, open, session, sessions, question, run] = blocks(sections.read);
assert.ok(list.items && detail.groups && taskProcess.scope === 'TASK' && stepProcess.scope === 'STEP'
  && events.hasMore === false && logs.items && open.requestId && session.sessionId && sessions.items && question.message && run.runId);
export const reads = { list, detail, taskProcess, stepProcess, completedStepProcess, stepProcessWithResult, events, logs, open, session, sessions, question, run };

export const alternatives = { remove, move, heartbeat, groupSummary };
export const alternativeAcks = { remove:removeAck, move:moveAck, heartbeat:heartbeatAck, groupSummary:groupSummaryAck };
export const live = blocks(sections.live);
export const sample = { description: '月结账差 1,200 元；目标契约推演，非数据库实测。数据库序号为数字，工作台公开水位为十进制字符串。',
  tables, transactions: tx.slice(0, 16), chatBranch: tx.slice(16), reads, executorPage, alternatives, alternativeAcks, ws: live,
  confirmedRuns: blocks(sections.confirm), controlReports: blocks(sections['control-report']),
  retraction: blocks(sections.retraction),
  final: { taskVersion: '8', feedSeq: '10', assignmentVersion: '2', lastTaskOutputSeq: '2', steps: { s1: '7', s2: '0' } } };
