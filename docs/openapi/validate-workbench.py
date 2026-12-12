"""Validate generated workbench contracts and their examples (openapi-spec-validator 0.7.x)."""
import json
import re
from pathlib import Path

from openapi_schema_validator import OAS30ReadValidator, OAS30WriteValidator
from openapi_spec_validator import validate


ROOT = Path(__file__).resolve().parent
CREATE = "/v1/internal/tasks"
SYNC = CREATE + "/{taskId}/sync"
MARKDOWN_CARD_DATA = {
    "description": "请选择：\n\n| 场景 | 说明 |\n| --- | --- |\n| **VAT** | 纳税申报（一般） |",
    "模板-信息": [{"templateFileName": "IT04M.xlsx", "备注": None}],
}


def local_schema(spec, node):
    """Expand local refs in these acyclic contract schemas without network resolution."""
    if isinstance(node, list):
        return [local_schema(spec, value) for value in node]
    if not isinstance(node, dict):
        return node
    if "$ref" in node:
        ref = node["$ref"]
        if not ref.startswith("#/components/"):
            raise ValueError(f"Non-local reference: {ref}")
        resolved = spec
        for key in ref[2:].split("/"):
            resolved = resolved[key]
        return local_schema(spec, resolved)
    return {key: local_schema(spec, value) for key, value in node.items()}


def validate_identity(spec, route, op):
    headers = [p for p in op.get("parameters", []) if p["in"] == "header"]
    tenant = [p for p in headers if p["name"].lower() == "x-tenant-id"]
    if route not in (CREATE, SYNC):
        if tenant or "AuthContextProvider" not in op["x-enterprise-authentication"]:
            raise ValueError(f"{route}: user identity must come from the chat provider")
        return
    if headers or op.get("security"):
        raise ValueError(f"{route}: machine writes must accept JSON without request identity headers")
    if route == CREATE:
        request = op["requestBody"]["content"]["application/json"]
        chat = next(ex["value"] for ex in request["examples"].values() if ex["value"]["channel"] == "CHAT")
        assert chat["sessionId"] and "taskCreationContext" not in chat
        base = {k: v for k, v in chat.items() if k != "sessionId"}
        validator = OAS30WriteValidator(local_schema(spec, request["schema"]))
        validator.validate({**base, "taskCreationContext": "legacy-token"})
        validator.validate({**chat, "taskCreationContext": "unused-token"})
        for keys in ({"owner"}, {"creator"}, {"owner", "creator"}):
            partial = {k: v for k, v in chat.items() if k not in keys}
            validator.validate(partial)
            partial.pop("sessionId")
            validator.validate({**partial, "taskCreationContext": "legacy-token"})
            for channel in ("EXTERNAL", "AGENT", "SCHEDULED"):
                assert not validator.is_valid({**partial, "channel": channel})
        for invalid in (base, {**chat, "sessionId": ""}, {**chat, "sessionId": "bad id"},
                        {**chat, "creator": {**chat["creator"], "type": "PRODUCT"}},
                        {**chat, "channel": "AGENT"}, {**base, "channel": "AGENT", "taskCreationContext": "token"}):
            assert not validator.is_valid(invalid), invalid
    if route == SYNC:
        missing = local_schema(spec, op["responses"]["404"])["content"]["application/json"]
        error = missing["examples"]["invisibleTask"]["value"]
        validator = OAS30ReadValidator(missing["schema"])
        validator.validate(error)
        if error != {"code": "TASK_RESOURCE_NOT_FOUND"} or validator.is_valid({**error, "feedSeq": "1"}):
            raise ValueError("A missing task must return only its error code")


def validate_confirmations(spec, schemas):
    route = "/v1/chat/tasks/{taskId}/steps/{stepId}/process"
    op = spec["paths"][route]["get"]
    params = {p["name"]: p["schema"] for p in op["parameters"] if p["in"] == "query"}
    assert params["include"]["enum"] == ["humanConfirmations"]
    limit = params["confirmationLimit"]
    assert (limit["minimum"], limit["maximum"], limit["default"]) == (1, 200, 50)
    examples = op["responses"]["200"]["content"]["application/json"]["examples"]
    assert "humanConfirmations" not in examples["monthlyClose"]["value"]
    data = examples["humanConfirmations"]["value"]["humanConfirmations"]
    validator = OAS30ReadValidator(local_schema(spec, schemas["HumanConfirmations"]))
    validator.validate(data)
    pending, handled = data["pending"][0], data["history"]["items"][0]
    renderer = "https://127.0.0.1/render/review"
    validator.validate({**data, "pending": [{**pending, "cardUrl": renderer, "data": MARKDOWN_CARD_DATA}],
                        "history": {"items": [{**handled, "cardUrl": renderer}], "nextCursor": None}})
    assert pending["waitEventId"] == handled["waitEventId"] and pending["cardId"] != handled["cardId"]
    assert handled["resultData"]["checks"][0]["passed"] is True
    assert handled["resultData"]["caseRef"] == handled["displayData"]["caseRef"]
    assert not validator.is_valid({**data, "pending": [{**pending, "resultData": {}}]})
    closed = {k: v for k, v in handled.items() if k not in ("handledAt", "handledBy", "resultSummary", "resultData")}
    for status in ("WITHDRAWN", "CLOSED_UNCONFIRMED"):
        validator.validate({**data, "history": {"items": [{**closed, "status": status, "displayData": MARKDOWN_CARD_DATA}],
                                                 "nextCursor": None}})
        assert not validator.is_valid({**data, "history": {"items": [{**closed, "status": status, "resultData": {}}],
                                                          "nextCursor": None}})
    validator.validate({**data, "history": {"items": [{**closed, "status": "HANDLED"}], "nextCursor": None}})
    for bad in ({**handled, "cardUrl": "/relative"}, {**handled, "data": {}}, {**handled, "canHandle": True},
                {**handled, "displayData": []}, {**handled, "displayData": None},
                {**closed, "status": "CLOSED_UNCONFIRMED", "handledBy": "user"}):
        if validator.is_valid({**data, "history": {"items": [bad], "nextCursor": None}}):
            raise ValueError(f"Invalid history card accepted: {bad}")


def validate_frontend_handbook(spec):
    path = ROOT.parent / "architecture/workbench/workbench-frontend-integration.md"
    book = path.read_text(encoding="utf-8")
    assert not re.search(r"\]\(|<a\s", book), "The frontend guide must be usable without following links"
    examples = [json.loads(raw) for raw in re.findall(r"^```json\n([\s\S]*?)^```$", book, re.M)]
    examples += [json.loads(raw) for raw in re.findall(r"^data: (\{.*\})$", book, re.M)]
    schemas = spec["components"]["schemas"]
    step = OAS30ReadValidator(local_schema(spec, schemas["StepProcess"]))
    event = OAS30ReadValidator(local_schema(spec, schemas["Event"]))
    for example in examples:
        if example.get("scope") == "STEP" and "operations" in example:
            step.validate(example)
        if example.get("type") == "task-event":
            event.validate(example)
    # The same business card is shown before and after handling, not two unrelated fixtures.
    cards = [e["humanConfirmations"] for e in examples if e.get("stepId") == "s-check" and "humanConfirmations" in e]
    before, after = cards
    pending, handled = before["pending"][0], after["history"]["items"][0]
    assert not after["pending"] and not before["history"]["items"]
    assert (pending["waitEventId"], pending["cardId"]) == (handled["waitEventId"], handled["cardId"])
    assert handled["displayData"] == pending["data"]
    assert handled["resultData"]["options"] == pending["data"]["options"]
    assert handled["resultData"]["selectedValue"] in [o["value"] for o in handled["resultData"]["options"]]


def validate_edition(path):
    spec = json.loads(path.read_text(encoding="utf-8"))
    validate(spec)
    count = 0
    for route, methods in spec["paths"].items():
        for method, op in methods.items():
            validate_identity(spec, route, op)
            messages = [(OAS30WriteValidator, op.get("requestBody", {}))]
            messages.extend((OAS30ReadValidator, local_schema(spec, part)) for part in op["responses"].values())
            for validator_type, part in messages:
                for media in part.get("content", {}).values():
                    validator = validator_type(local_schema(spec, media["schema"]))
                    for name, example in media.get("examples", {}).items():
                        errors = list(validator.iter_errors(example["value"]))
                        if errors:
                            raise ValueError(f"{method} {route} ({name}): {errors[0].message}")
                        count += 1
    schemas = spec["components"]["schemas"]
    if path.name == "workbench-frontend-v1.json":
        validate_frontend_handbook(spec)
    if "Change" in schemas:
        strict = OAS30WriteValidator(local_schema(spec, schemas["StateBatch"]))
        relaxed = OAS30WriteValidator(local_schema(spec, schemas["RelaxedStateBatch"]))
        envelope = {"kind": "STATE_CHANGE", "eventId": "progress", "agentId": "lead", "assignmentVersion": "1"}
        report = {"type": "step.updated", "data": {"stepId": "s1", "status": "COMPLETED"}}
        relaxed.validate({**envelope, "changes": [report]})
        assert not strict.is_valid({**envelope, "changes": [report]})
        supplement = {"type": "step.updated", "data": {"stepId": "s1", "resultUrl": "https://finance.example.invalid/result"}}
        relaxed.validate({**envelope, "changes": [supplement]})
        assert not strict.is_valid({**envelope, "expectedTaskVersion": "1", "changes": [supplement]})
        for control in [
            {"type": "step.removed", "data": {"stepId": "s1"}},
            {"type": "task.updated", "data": {"participants": []}},
            {"type": "task.updated", "data": {"status": "TERMINATED"}},
            {"type": "step.updated", "data": {"stepId": "s1", "executingAgents": []}},
        ]:
            mixed = {**envelope, "changes": [report, control]}
            assert not relaxed.is_valid(mixed)
            relaxed.validate({**mixed, "expectedTaskVersion": "2"})
        change = OAS30WriteValidator(local_schema(spec, schemas["Change"]))
        patch = dict(description=None, statusDescription=None, summary=None, groupId=None, plannedStart=None, plannedEnd=None)
        change.validate({"type": "step.updated", "data": {"stepId": "s.1", **patch}})
        change.validate({"type": "task.updated", "data": {"description": None, "progressSummary": None,
                         "statusDescription": None, "businessCode": None, "taskContext": None, "plannedEnd": None}})
        change.validate({"type": "step.upsert", "data": {"stepId": "s_1", "title": "复核 人工"}})
        for kind in ("step.updated", "step.upsert"):
            data = {"stepId": "s1", "status": "COMPLETED", "executionDetails": [{"title": "核对"}]}
            change.validate({"type": kind, "data": data})
            link = "https://finance.example.invalid/reviews/J17"
            complete = {"stepId": "s1", "status": "COMPLETED", "summary": "复核完成"}
            for fields in ({}, {"resultUrl": link}, {"resultUrl": link, "executionDetails": []}):
                change.validate({"type": kind, "data": {**complete, **fields}})
            for invalid_url in (None, {}, "", "/relative", "http://finance.example.invalid/",
                                "https://reviewer@finance.example.invalid/", link + "x" * 2049):
                if change.is_valid({"type": kind, "data": {**complete, "resultUrl": invalid_url}}):
                    raise ValueError(f"{kind} accepts an invalid resultUrl: {invalid_url!r}")
            for status in ({}, {"status": "RUNNING"}):
                if change.is_valid({"type": kind, "data": {"stepId": "s1", "resultUrl": link, **status}}):
                    raise ValueError(f"{kind} accepts resultUrl without completion")
            for invalid in [{"status": "RUNNING"}, {"executionDetails": None}, {"executionDetails": [{}]},
                            {"executionDetails": [{"title": " "}]}, {"executionDetails": [{"title": "核对", "other": 1}]}]:
                if change.is_valid({"type": kind, "data": {**data, **invalid}}):
                    raise ValueError(f"Invalid completion details accepted: {invalid}")
        wait_example = spec["paths"][SYNC]["post"]["requestBody"]["content"]["application/json"]["examples"]["waitWithCards"]["value"]
        wait_change = wait_example["changes"][0]
        wait_data = wait_change["data"]
        card = wait_data["humanConfirmations"][0]
        assert card["data"]["options"] and card["visibleUserIds"]
        raw_strict = OAS30WriteValidator(local_schema(spec, schemas["OutputBatch"]))
        raw_relaxed = OAS30WriteValidator(local_schema(spec, schemas["RelaxedStepOutputBatch"]))
        markdown_card = {**card, "data": MARKDOWN_CARD_DATA}
        markdown_change = {**wait_change, "data": {**wait_data, "humanConfirmations": [markdown_card]}}
        for validator in (strict, relaxed):
            validator.validate({**wait_example, "changes": [markdown_change]})

        def step_output(descriptor):
            return {"kind": "OUTPUT_FRAMES", "scope": "STEP", "stepId": "s1", "agentId": "lead",
                    "assignmentVersion": "1", "firstFrameNo": "1", "operationId": "op1",
                    "frames": [{**descriptor, "type": "workbench.step_card", "purpose": "HUMAN",
                                "action": "UPSERT", "waitEventId": "wait-1", "appId": "finance"}]}

        for validator in (raw_strict, raw_relaxed):
            validator.validate(step_output(markdown_card))
        for audience in [{}, {"visibleUserIds": []}, {"visibleUserIds": None}, {"visibleUserIds": "u1"},
                         {"visibleUserIds": [7, "u1"]}]:
            new_card = {k: v for k, v in card.items() if k != "visibleUserIds"} | audience
            event = {**wait_change, "data": {**wait_data, "humanConfirmations": [new_card]}}
            req = {**wait_example, "changes": [event]}
            assert not strict.is_valid(req)
            relaxed.validate(req)
            output = step_output(new_card)
            assert not raw_strict.is_valid(output)
            raw_relaxed.validate(output)
        change.validate({"type": "step.updated", "data": {k: v for k, v in wait_data.items() if k != "status"}})
        renderer_card = {**card, "cardUrl": "https://127.0.0.1/render/review"}
        change.validate({"type": "step.updated", "data": {**wait_data, "humanConfirmations": [renderer_card]}})
        for kind, modified in [
                ("step.upsert", wait_data),
                ("step.updated", {**wait_data, "humanConfirmations": [{**card, "cardUrl": "/relative"}]}),
                ("step.updated", {**wait_data, "status": "RUNNING"}),
                ("step.updated", {**wait_data, "humanConfirmations": []}),
                ("step.updated", {**wait_data, "humanConfirmations": None}),
                ("step.updated", {**wait_data, "humanConfirmations": [{**card, "waitEventId": "client"}]}),
                ("step.updated", {**wait_data, "humanConfirmations": [{**card, "visibleUserIds": []}]})]:
            if change.is_valid({"type": kind, "data": modified}):
                raise ValueError("Invalid inline human confirmation accepted")
        receipt = {"stepId": "s.1", "waitEventId": "wait-1", "cardId": "same-card", "receiptId": "r1"}
        handled = "step.card_handled"
        change.validate({"type": handled, "data": receipt})
        for result in ({}, MARKDOWN_CARD_DATA):
            change.validate({"type": handled, "data": {**receipt, "resultData": result}})
        change.validate({"type": handled, "data": {**receipt, "handledAt": "2026-12-07T01:02:03Z",
                        "handledBy": "reviewer", "resultSummary": "J17"}})
        invalid = [{k: v for k, v in receipt.items() if k != key} for key in receipt]
        invalid.extend({**receipt, "resultData": value} for value in (None, [], 3, "text"))
        invalid.extend([{**receipt, "unexpected": 1}, {**receipt, "handledBy": None},
                        {**receipt, "resultSummary": " "}, {**receipt, "resultSummary": "x" * 1001}])
        if any(change.is_valid({"type": handled, "data": bad}) for bad in invalid):
            raise ValueError("Invalid handling receipt accepted")
        if change.is_valid({"type": "step.updated", "data": {"stepId": "非机读 ID"}}):
            raise ValueError("stepId must be a machine identifier")
    if "StepProcess" in schemas:
        route = "/v1/chat/tasks/{taskId}/steps/{stepId}/process"
        examples = spec["paths"][route]["get"]["responses"]["200"]["content"]["application/json"]["examples"]
        assert examples["completedWithResult"]["value"]["resultUrl"] == "https://finance.example.invalid/reviews/J17"
        assert "resultUrl" not in examples["completedWithoutStream"]["value"]
    if "HumanConfirmations" in schemas:
        validate_confirmations(spec, schemas)
    if "x-workbench-websocket" in spec:
        events = OAS30ReadValidator(local_schema(spec, spec["components"]["schemas"]["Event"]))
        live = spec["x-workbench-websocket"]
        for message in [*live["examples"], live["retraction"]]:
            if message["type"] == "task-event":
                events.validate(message)
        action = OAS30WriteValidator(local_schema(spec, spec["components"]["schemas"]["WorkbenchAction"]))
        for bad in ["带空格 ID", "a/b", "a"*129]:
            if action.is_valid({"action":"START","requestId":bad,"expectedTaskVersion":"1"}):
                raise ValueError("Invalid action requestId")
        notice = OAS30ReadValidator(local_schema(spec, schemas["PublicChange"]))
        notice.validate({"type":"task.updated","objectId":"t","data":{"title":"新标题"},"refresh":True})
        receipt_notice = {"type": "step.card_handled", "objectId": "s", "refresh": True}
        notice.validate(receipt_notice)
        for bad in [{"type": "step.updated", "objectId": "s", "refresh": True,
                     "data": {"status": "COMPLETED", "resultUrl": "https://finance.example.invalid/reviews/J17"}},
                    {**receipt_notice, "data": {"summary": "private"}},
                    {"type": "step.card_handled", "objectId": "s"},
                    {"type":"task.updated","objectId":"t","executorsChanged":True},
                    {"type":"step.updated","objectId":"s","data":{"executingAgents":[]}}]:
            if notice.is_valid(bad):
                raise ValueError(f"Invalid public change: {bad}")
        for kind in ["TERMINATE", "DELETE"]:
            base = {"action": kind, "requestId": "req", "expectedTaskVersion": "1"}
            for invalid in [base, {**base, "confirmed": True}, {**base, "confirmationToken": ""}]:
                if action.is_valid(invalid):
                    raise ValueError(f"{kind} accepts missing/invalid confirmation")
    print(f"{path.name}: OpenAPI 3.0, {count} named JSON examples")


if __name__ == "__main__":
    for edition in ["tasks", "agent", "frontend"]:
        validate_edition(ROOT / f"workbench-{edition}-v1.json")
