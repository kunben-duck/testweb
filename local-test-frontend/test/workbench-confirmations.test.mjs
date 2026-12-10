import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { bindStepDetails, confirmationPath, productActionUrl } from "../public/workbench-confirmations.js";

const routes = { finance: { review: "https://finance.example.invalid/check" } };
const step = { taskId: "task-1", stepId: "s1" };
const card = { appId: "finance", cardType: "review", cardId: "a", waitEventId: "w1", status: "PENDING", canHandle: true,
  data: { caseRef: "private-17", url: "https://elsewhere.invalid" } };
const snapshot = { status: "WAITING_HUMAN", waitEventId: "w1" };

test("step detail requests separate pages for operations and confirmations", () => {
  const url = new URL(confirmationPath(step, "a+b/c=", "op/1+"), "http://localhost");
  assert.equal(url.pathname, "/v1/chat/tasks/task-1/steps/s1/process");
  assert.equal(url.searchParams.get("include"), "humanConfirmations");
  assert.equal(url.searchParams.get("confirmationCursor"), "a+b/c=");
  assert.equal(url.searchParams.get("cursor"), "op/1+");
  assert.equal(url.searchParams.get("limit"), "20");
  assert.equal(url.searchParams.get("confirmationLimit"), "20");
});

test("a pending card opens its configured product with only the card instance identity", () => {
  const url = new URL(productActionUrl(routes, step, snapshot, card));
  assert.equal(url.origin + url.pathname, routes.finance.review);
  assert.deepEqual(Object.fromEntries(url.searchParams), { ...step, waitEventId: "w1", cardId: "a" });
});

test("a handled card cannot open while a sibling card is still pending in the same round", () => {
  for (const changes of [{ status: "HANDLED" }, { status: "WITHDRAWN" }, { canHandle: false }, { waitEventId: "w0" }]) {
    assert.equal(productActionUrl(routes, step, snapshot, { ...card, ...changes }), null);
  }
  assert.ok(productActionUrl(routes, step, snapshot, { ...card, cardId: "b" }));
  assert.equal(productActionUrl(routes, step, { ...snapshot, status: "RUNNING" }, card), null);
});

test("an unknown product or unsafe product URL never produces a handling action", () => {
  for (const url of [undefined, "/local", "http://other.invalid", "javascript:alert(1)", "https://user:pass@other.invalid/"]) {
    assert.equal(productActionUrl({ finance: { review: url } }, step, snapshot, card), null);
  }
});

const tick = () => new Promise(resolve => setImmediate(resolve));

// Bind the actual dialog IDs so renamed or missing controls fail the tests.
function stepDialog(t, read, openFeed, renderConfirmation) {
  class Element extends EventTarget {
    children = [];
    classList = { add: name => { this.className = [this.className, name].filter(Boolean).join(" "); } };
    get firstElementChild() { return this.children[0]; }
    constructor(tag) { super(); this.tagName = tag; }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    showModal() { this.open = true; }
    focus() {}
  }
  const html = readFileSync(new URL("../public/index.html", import.meta.url), "utf8");
  const ui = Object.fromEntries([...html.matchAll(/id="(\w+)"/g)].map(([, id]) => [id, new Element()]));
  const events = new EventTarget();
  globalThis.Element = Element;
  globalThis.document = { getElementById: id => ui[id], createElement: tag => new Element(tag) };
  globalThis.window = Object.assign(events, { setInterval: () => undefined, location: {
    assign: () => assert.fail("opening a card that was just handled")
  } });
  t.after(() => { delete globalThis.window; delete globalThis.document; delete globalThis.Element; });
  ui.stepLookup.elements = { taskId: { value: step.taskId, focus() {} }, stepId: { value: step.stepId } };
  bindStepDetails(read, () => routes, openFeed, renderConfirmation);
  ui.openStepDetails.onclick();
  ui.stepLookup.onsubmit({ preventDefault() {} });
  return ui;
}

test("a host can render pending and read-only cards using their selected templates", async t => {
  const cardUrl = "https://cards.example.invalid/transit/index.js";
  const shown = [];
  const historyData = { question: "是否通过复核？", options: [{ value: "ok", label: "通过" }] };
  const handledData = { ...historyData, answer: { value: "ok" } };
  const ui = stepDialog(t, async () => ({ ...snapshot, humanConfirmations: {
    pending: [{ ...card, cardUrl }], history: { items: [
      { ...card, status: "HANDLED", canHandle: false, cardUrl, displayData: historyData, resultData: handledData },
      { ...card, cardId: "b", status: "HANDLED", canHandle: false, cardUrl, displayData: historyData }
    ] }
  } }), undefined, async input => {
    shown.push(input);
    return document.createElement("custom-review");
  });
  await tick();
  assert.deepEqual(shown, [
    { cardUrl, data: card.data, readOnly: false },
    { cardUrl, data: handledData, readOnly: true },
    { cardUrl, data: historyData, readOnly: true }
  ]);
  const pending = ui.pendingConfirmations.children[0];
  assert.equal(pending.children[2].firstElementChild.tagName, "custom-review");
  const historical = ui.confirmationHistory.children[0].children[2];
  assert.match(historical.firstElementChild.className, /visually-hidden/);
  assert.equal(historical.children[1].inert, true);
  assert.equal(historical.children[1].firstElementChild.tagName, "custom-review");
  let opened;
  window.location.assign = url => { opened = url; };
  await pending.children.at(-1).onclick();
  assert.equal(opened, productActionUrl(routes, step, snapshot, card));
});

test("built-in history displays the submitted answer and original options as read-only text", async t => {
  const questionnaire = { question: "是否确认授权？", options: [{ value: "yes", label: "允许授权" }] };
  const answered = { ...questionnaire, answers: [{ label: "用户已同意", actionUrl: "https://answer.example.invalid/" }] };
  const ui = stepDialog(t, async () => ({ ...snapshot, humanConfirmations: {
    pending: [], history: { items: [
      { ...card, status: "HANDLED", canHandle: false, displayData: questionnaire, resultData: answered },
      { ...card, cardId: "c", status: "WITHDRAWN", canHandle: false, displayData: questionnaire }
    ] }
  } }));
  await tick();
  const descendants = el => [el, ...el.children.flatMap(descendants)];
  const [handled, withdrawn] = ui.confirmationHistory.children.map(descendants);
  assert.ok([handled, withdrawn].every(fields => [questionnaire.question, "允许授权"]
    .every(text => fields.some(el => el.textContent === text))));
  assert.ok(handled.some(el => el.textContent === "用户已同意"));
  assert.ok(handled.some(el => el.textContent === answered.answers[0].actionUrl));
  assert.ok(withdrawn.every(el => el.textContent !== "用户已同意"));
  assert.ok([...handled, ...withdrawn].every(el => !el.href && !el.onclick && el.tagName !== "button"));
});

test("built-in confirmation fields remain available without a usable card template", async t => {
  const attempted = [];
  const cards = [undefined, "/relative", "https://cards.example.invalid/unavailable.js"].map(
    (cardUrl, index) => ({ ...card, cardId: String(index), cardUrl })
  );
  const ui = stepDialog(t, async () => ({ ...snapshot, humanConfirmations: {
    pending: cards, history: { items: [] }
  } }), undefined, async ({ cardUrl }) => {
    attempted.push(cardUrl);
    throw new Error("Unknown template");
  });
  await tick();
  assert.deepEqual(attempted, [cards[2].cardUrl]);
  const rows = ui.pendingConfirmations.children;
  const texts = el => [el.textContent, ...el.children.flatMap(texts)];
  assert.equal(rows.length, 3);
  assert.ok(rows.every(row => texts(row).includes(card.data.caseRef)));
});

test("a confirmation change on older pages preserves the operation page and revocation clears the detail", async t => {
  const otherCard = { ...card, cardId: "b" };
  let pending = [card, otherCard], staleCursor = false, revoked = false;
  const handled = { ...card, status: "HANDLED", canHandle: false, resultSummary: "J17" };
  const ui = stepDialog(t, async path => {
    if (revoked) throw Object.assign(new Error("TASK_RESOURCE_NOT_FOUND"), { status: 404 });
    const params = new URL(path, "http://localhost").searchParams;
    const after = params.get("confirmationCursor");
    const op = params.get("cursor");
    if (after && staleCursor) throw Object.assign(new Error("expired"), { code: "INVALID_cursor" });
    return { ...snapshot, operations: [{ operationId: op ? "op-2" : "op-1" }], nextCursor: op ? null : "op-token",
      humanConfirmations: { pending, history: {
      items: [{ ...handled, title: after ? "older" : "newer" }], nextCursor: after ? null : "token"
    } } };
  });
  await tick();
  assert.equal(ui.stepResults.hidden, false);
  assert.equal(ui.pendingConfirmations.children.length, 2);
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "newer");
  assert.ok(ui.confirmationHistory.children[0].children.every(el => !el.onclick));

  ui.nextConfirmationPage.onclick();
  await tick();
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "older");
  assert.equal(ui.stepOperations.children[0].children[0].textContent, "op-1");
  ui.nextOperationPage.onclick();
  await tick();
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "older");
  assert.equal(ui.stepOperations.children[0].children[0].textContent, "op-2");
  pending = [otherCard];
  staleCursor = true;
  await ui.pendingConfirmations.children[0].children.at(-1).onclick();
  assert.equal(ui.previousConfirmationPage.disabled, true);
  assert.equal(ui.pendingConfirmations.children.length, 1);
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "newer");
  assert.equal(ui.stepOperations.children[0].children[0].textContent, "op-2");
  assert.equal(ui.operationPageNumber.textContent, "第 2 页");
  assert.equal(ui.stepNotice.textContent, "该待办已变更，请查看最新步骤详情");
  ui.previousOperationPage.onclick();
  await tick();
  assert.equal(ui.stepOperations.children[0].children[0].textContent, "op-1");
  revoked = true;
  window.dispatchEvent(new Event("focus"));
  await tick();
  assert.equal(ui.stepResults.hidden, true);
  assert.equal(ui.pendingConfirmations.children.length + ui.confirmationHistory.children.length, 0);
  assert.equal(ui.stepOperations.children.length, 0);
});

test("only a completed step's explicit result opens a product page while its history and actions stay read-only", async t => {
  const url = "https://finance.example.invalid/cases/17?view=final#receipt";
  const payload = {
    status: "COMPLETED", summary: "凭证已复核", resultUrl: url,
    executionDetails: [{ title: "复核", result: "账实相符" }],
    operations: [{ operationId: "op-1", content: "已查账", parts: [
      { title: "核对凭证", contentText: "凭证已登记", visible: true },
      { title: "仅内部显示", visible: false },
      { title: "业务过程卡", payload: { url }, visible: true }
    ] }],
    humanConfirmations: { pending: [], history: { items: [
      { ...card, status: "HANDLED", canHandle: false, resultSummary: "J17" }
    ] } }
  };
  let revoke = false;
  const ui = stepDialog(t, async () => {
    if (revoke) throw new Error("TASK_RESOURCE_NOT_FOUND");
    return payload;
  });
  const refresh = async () => { window.dispatchEvent(new Event("focus")); await tick(); };
  const descendants = element => element.children.flatMap(child => [child, ...descendants(child)]);
  await tick();
  const [link] = ui.stepResultLink.children;
  assert.equal(ui.stepResultCard.hidden, false);
  assert.equal(link.tagName, "a");
  assert.equal(link.href, url);
  assert.equal(link.target, "_blank");
  assert.equal(link.rel, "noopener noreferrer");
  assert.equal(ui.stepSummary.textContent, payload.summary);
  assert.equal(ui.executionDetailsSection.hidden, false);
  assert.equal(ui.executionDetails.children[0].children[1].textContent, "账实相符");
  assert.ok(descendants(ui.stepOperations).some(el => el.textContent === "凭证已登记"));
  assert.ok(descendants(ui.stepOperations).every(el => el.textContent !== "仅内部显示"));
  assert.ok(descendants(ui.confirmationHistory).some(el => el.textContent === "J17"));
  assert.ok([ui.stepOperations, ui.executionDetails, ui.confirmationHistory]
    .flatMap(descendants).every(el => !el.href && !el.onclick));

  payload.status = "RUNNING";
  await refresh();
  assert.equal(ui.stepResultCard.hidden, true);
  assert.equal(ui.stepResultLink.children.length, 0);
  payload.status = "COMPLETED";
  for (const unsafe of [undefined, null, "", "javascript:alert(1)", "http://host.invalid/", "//host.invalid/",
    "https://user:pw@host.invalid/", "https:/host.invalid", "https://host.invalid:0/"]) {
    payload.resultUrl = unsafe;
    await refresh();
    assert.equal(ui.stepResultCard.hidden, true);
    assert.equal(ui.stepResultLink.children.length, 0);
    assert.equal(ui.stepSummary.textContent, payload.summary);
  }
  delete payload.executionDetails;
  payload.resultUrl = url;
  await refresh();
  assert.equal(ui.executionDetailsSection.hidden, true);
  assert.equal(ui.stepResultCard.hidden, false);
  revoke = true;
  await refresh();
  assert.equal(ui.stepResultLink.children.length, 0);
  assert.equal(ui.stepResults.hidden, true);
});


test("a step card notification refreshes audience-filtered options and closing the dialog releases the feed", async t => {
  const streams = [];
  let reads = 0;
  let pending = [];
  const ui = stepDialog(t, async () => {
    reads++;
    return { ...snapshot, lastOutputSeq: String(8 + reads), humanConfirmations: { pending, history: { items: [] } } };
  }, path => {
    const stream = new EventTarget();
    stream.path = path;
    stream.close = () => { stream.closed = true; };
    streams.push(stream);
    return stream;
  });
  const texts = el => [el.textContent, ...el.children.flatMap(texts)].filter(Boolean);
  const deliver = (source, event) => source.dispatchEvent(Object.assign(new Event("task-event"), {
    data: JSON.stringify({ details: { event } })
  }));
  await tick();
  assert.equal(streams.length, 1);
  const url = new URL(streams[0].path, "http://localhost");
  assert.equal(url.pathname, "/v1/chat/tasks/task-1/events/stream");
  assert.deepEqual(Object.fromEntries(url.searchParams), { scope: "STEP", stepId: "s1", afterSeq: "9" });
  pending = [{ ...card, data: { prompt: "请选择", options: [{ value: "ok", label: "同意" }, { value: "no", label: "退回" }] } }];
  deliver(streams[0], { type: "runtime.card", payload: { data: { options: [{ value: "hidden", label: "其他人的选项" }] } } });
  await tick();
  const labels = texts(ui.pendingConfirmations);
  assert.ok(["请选择", "可选项", "同意", "退回"].every(label => labels.includes(label)));
  assert.ok(!labels.includes("其他人的选项"));
  assert.equal(streams.length, 1);
  pending = [];
  deliver(streams[0], { refresh: true });
  await tick();
  assert.equal(ui.pendingConfirmations.children.length, 1);
  assert.ok(!texts(ui.pendingConfirmations).includes("同意"));
  streams[0].dispatchEvent(new Event("refresh-required"));
  await tick();
  assert.equal(streams[0].closed, true);
  assert.equal(streams.length, 2);
  ui.stepDetails.dispatchEvent(new Event("close"));
  assert.equal(streams[1].closed, true);
  const before = reads;
  deliver(streams[1], { refresh: true });
  await tick();
  assert.equal(reads, before);
});
