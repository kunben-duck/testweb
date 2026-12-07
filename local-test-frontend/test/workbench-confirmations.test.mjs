import { test } from "node:test";
import assert from "node:assert/strict";
import { confirmationPath, productActionUrl } from "../public/workbench-confirmations.js";

const routes = { finance: { review: "https://finance.example.invalid/check" } };
const step = { taskId: "task-1", stepId: "s1" };
const card = { appId: "finance", cardType: "review", cardId: "a", waitEventId: "w1", status: "PENDING", canHandle: true,
  data: { caseRef: "private-17", url: "https://elsewhere.invalid" } };
const snapshot = { status: "WAITING_HUMAN", waitEventId: "w1" };

test("step detail uses the separate history cursor including when the token has special characters", () => {
  const url = new URL(confirmationPath(step, "a+b/c="), "http://localhost");
  assert.equal(url.pathname, "/v1/chat/tasks/task-1/steps/s1/process");
  assert.equal(url.searchParams.get("include"), "humanConfirmations");
  assert.equal(url.searchParams.get("confirmationCursor"), "a+b/c=");
  assert.equal(url.searchParams.has("cursor"), false);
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

// Exercise the controls against user-scoped responses without browser or DOM package dependencies.
test("step detail keeps the latest pending set, paginates history and drops cards on loss of access", async t => {
  const { bindStepDetails } = await import("../public/workbench-confirmations.js");
  class Element extends EventTarget {
    children = [];
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    showModal() { this.open = true; }
    focus() {}
  }
  const dialogIds = ["openStepDetails", "closeStepDetails", "stepDetails", "stepLookup", "stepNotice", "stepResults",
    "pendingConfirmations", "confirmationHistory", "previousConfirmationPage", "nextConfirmationPage"];
  const ui = Object.fromEntries(dialogIds.map(id => [id, new Element()]));
  const events = new EventTarget();
  globalThis.document = { getElementById: id => ui[id], createElement: () => new Element() };
  globalThis.window = Object.assign(events, { setInterval: () => undefined, location: {
    assign: () => assert.fail("opening a card that was just handled")
  } });
  t.after(() => { delete globalThis.window; delete globalThis.document; });
  ui.stepLookup.elements = { taskId: { value: step.taskId, focus() {} }, stepId: { value: step.stepId } };

  const otherCard = { ...card, cardId: "b" };
  let pending = [card, otherCard], staleCursor = false, revoked = false;
  const handled = { ...card, status: "HANDLED", canHandle: false, resultSummary: "J17" };
  bindStepDetails(async path => {
    if (revoked) throw Object.assign(new Error("TASK_RESOURCE_NOT_FOUND"), { status: 404 });
    const after = new URL(path, "http://localhost").searchParams.get("confirmationCursor");
    if (after && staleCursor) throw Object.assign(new Error("expired"), { code: "INVALID_cursor" });
    return { ...snapshot, humanConfirmations: { pending, history: {
      items: [{ ...handled, title: after ? "older" : "newer" }], nextCursor: after ? null : "token"
    } } };
  }, () => routes);
  const tick = () => new Promise(resolve => setImmediate(resolve));

  ui.openStepDetails.onclick();
  ui.stepLookup.onsubmit({ preventDefault() {} });
  await tick();
  assert.equal(ui.stepResults.hidden, false);
  assert.equal(ui.pendingConfirmations.children.length, 2);
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "newer");
  assert.ok(ui.confirmationHistory.children[0].children.every(el => !el.onclick));

  ui.nextConfirmationPage.onclick();
  await tick();
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "older");
  pending = [otherCard];
  staleCursor = true;
  await ui.pendingConfirmations.children[0].children.at(-1).onclick();
  assert.equal(ui.previousConfirmationPage.disabled, true);
  assert.equal(ui.pendingConfirmations.children.length, 1);
  assert.equal(ui.confirmationHistory.children[0].children[0].textContent, "newer");
  assert.equal(ui.stepNotice.textContent, "该待办已变更，请查看最新步骤详情");

  revoked = true;
  events.dispatchEvent(new Event("focus"));
  await tick();
  assert.equal(ui.stepResults.hidden, true);
  assert.equal(ui.pendingConfirmations.children.length + ui.confirmationHistory.children.length, 0);
});
