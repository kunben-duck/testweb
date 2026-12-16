"""Validate the standalone calendar OpenAPI and its published integration examples."""
import json
import re
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate


ROOT = Path(__file__).resolve().parent
MANUALS = ROOT.parent / "architecture" / "workbench"
CARDS = "/v1/chat/calendars"
REMINDERS = CARDS + "/{calendarId}/activities"
REGISTER = "/v1/internal/calendars/{calendarId}/activities"


def examples(file):
    return [json.loads(body) for body in re.findall(
        r"^```json\n(.*?)^```", (MANUALS / file).read_text(encoding="utf-8"), re.M | re.S)]


def expand(spec, node):
    """Resolve only in-document refs; a downloaded copy must work by itself."""
    if isinstance(node, list):
        return [expand(spec, item) for item in node]
    if not isinstance(node, dict):
        return node
    node = dict(node)
    if "$ref" in node:
        ref = node.pop("$ref")
        assert ref.startswith("#/components/"), ref
        value = spec
        for key in ref[2:].split("/"):
            value = value[key]
        return {**expand(spec, value), **expand(spec, node)}
    return {key: expand(spec, value) for key, value in node.items()}


def main():
    spec = json.loads((ROOT / "workbench-calendar-v1.json").read_text(encoding="utf-8"))
    paths = expand(spec, spec["paths"])
    validate(spec)
    assert {(p, method) for p, item in paths.items() for method in item} == {
        (CARDS, "post"), (CARDS, "get"), (REMINDERS, "get"), (REGISTER, "post")}
    for path, methods in paths.items():
        for op in methods.values():
            authority = "internal-gateway" if path == REGISTER else "AuthContextProvider"
            assert op["x-enterprise-authentication"] == authority
            for message in [*op["responses"].values(), *([op["requestBody"]] if "requestBody" in op else [])]:
                media = message["content"]["application/json"]
                Draft202012Validator(media["schema"], format_checker=FormatChecker()).validate(media["example"])

    def schema(path, method, status=None):
        op = paths[path][method]
        msg = op["responses"][status] if status else op["requestBody"]
        return Draft202012Validator(msg["content"]["application/json"]["schema"], format_checker=FormatChecker())

    create = schema(CARDS, "post")
    card_fields = {"calendarname", "appId"}
    assert set(create.schema["properties"]) == set(create.schema["required"]) == card_fields
    assert create.schema["additionalProperties"] is False
    assert "503" not in paths[CARDS]["post"]["responses"]
    card = paths[CARDS]["post"]["requestBody"]["content"]["application/json"]["example"]
    for field in card_fields:
        assert not create.is_valid({k: v for k, v in card.items() if k != field}), field
    for value in ("a", "A_1.b-2", "a" * 128):
        create.validate({**card, "appId": value})
    for value in (None, 1, "", " ", "bad id", "bad/id", "应用", "a" * 129):
        assert not create.is_valid({**card, "appId": value}), value
    for field in ("tenantId", "userId", "calendarId"):
        assert not create.is_valid({**card, field: "x"}), field

    frontend = examples("前端日历对接指南.md")
    for path, method, status, keys in [
        (CARDS, "post", None, card_fields), (CARDS, "post", "201", {"calendarId", "calendarname"}),
        (CARDS, "get", "200", {"items"}), (REMINDERS, "get", "200", {"calendarId", "items", "nextCursor"}),
    ]:
        body, = (block for block in frontend if set(block) == keys)
        schema(path, method, status).validate(body)

    registration = schema(REGISTER, "post")
    fields = {"requestId", "activities"}
    assert set(registration.schema["properties"]) == fields
    assert set(registration.schema["required"]) == fields
    assert registration.schema["additionalProperties"] is False
    example = paths[REGISTER]["post"]["requestBody"]["content"]["application/json"]["example"]
    assert set(example) == fields
    for manual in ["领域Agent日历日程与任务对接指南.md", "calendar-activity-task-design.md"]:
        blocks = examples(manual)
        batch, = (b for b in blocks if "requestId" in b and "activities" in b)
        receipt, = (b for b in blocks if "calendarId" in b and "activities" in b)
        assert set(batch) == fields, manual
        registration.validate(batch)
        for status in ("201", "200"):
            schema(REGISTER, "post", status).validate(receipt)
        assert [(r["taskDetail"], r["triggerAt"]) for r in batch["activities"]] == [
            (r["taskDetail"], r["triggerAt"]) for r in receipt["activities"]]
        dispatch, = (b for b in blocks if "scheduleTrigger" in b)
        trigger = dispatch["scheduleTrigger"]
        assert set(trigger) == {"activityId", "triggerId"} and trigger["triggerId"], manual
        assert trigger["activityId"] == receipt["activities"][0]["activityId"], manual
        assert dispatch["query"] == batch["activities"][0]["taskDetail"], manual
        assert isinstance(dispatch["globalUserId"], str) and dispatch["globalUserId"].strip(), manual
        assert dispatch["globalUserId"] == batch["activities"][0]["activityowner"], manual
        for task in (b for b in blocks if b.get("channel") == "AGENT"):
            assert task["owner"]["id"] == dispatch["globalUserId"], manual
        assert dispatch["skillId"] and dispatch["skillId"] != batch["activities"][0]["agentId"], manual

    assert {"401", "403"}.isdisjoint(paths[REGISTER]["post"]["responses"])
    for field in fields:
        assert not registration.is_valid({k: v for k, v in example.items() if k != field}), field
    assert not registration.is_valid({**example, "requestId": " "})
    for field in ("scheduleTrigger", "taskId", "arrangerId", "creationChatSkillId", "skillId", "allowedAgentIds"):
        assert not registration.is_valid({**example, field: "x"}), field
    item = batch["activities"][0]
    assert not registration.is_valid({**batch, "activities": [{k: v for k, v in item.items() if k != "activityowner"}]})
    for field in ("tenantId", "userId", "appId", "scheduleTrigger", "creationChatSkillId", "skillId", "taskId"):
        assert not registration.is_valid({**batch, "activities": [{**item, field: "x"}]}), field
    assert not registration.is_valid({**batch, "activities": []})
    assert not registration.is_valid({**batch, "activities": [{**item, "triggerAt": "2026-12-21"}]})
    assert not schema(REGISTER, "post", "200").is_valid(
        {**receipt, "activities": [{**receipt["activities"][0], "taskId": "task_live"}]})

    page, = (b for b in frontend if "nextCursor" in b)
    reminders = schema(REMINDERS, "get", "200")
    row = page["items"][0]
    for created, task, valid in [(False, None, True), (True, None, True), (True, "task_1", True),
                                 (False, "task_1", False)]:
        assert reminders.is_valid({**page, "items": [{**row, "taskCreated": created, "taskId": task}]}) == valid
    for field in ("sessionId", "runId", "taskDetail", "participant", "triggerId", "dispatchSkillId"):
        assert not reminders.is_valid({**page, "items": [{**row, field: "private"}]}), field
    print("Calendar OpenAPI: 4 operations, examples, replay and reminder privacy checks passed.")


if __name__ == "__main__":
    main()
