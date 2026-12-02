"""Validate generated workbench contracts and their examples (openapi-spec-validator 0.7.x)."""
import json
from pathlib import Path

from openapi_schema_validator import OAS30ReadValidator, OAS30WriteValidator
from openapi_spec_validator import validate


ROOT = Path(__file__).resolve().parent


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


def validate_edition(path):
    spec = json.loads(path.read_text(encoding="utf-8"))
    validate(spec)
    count = 0
    for route, methods in spec["paths"].items():
        for method, op in methods.items():
            messages = [(OAS30WriteValidator, op.get("requestBody", {}))]
            messages.extend((OAS30ReadValidator, part) for part in op["responses"].values())
            for validator_type, part in messages:
                for media in part.get("content", {}).values():
                    validator = validator_type(local_schema(spec, media["schema"]))
                    for name, example in media.get("examples", {}).items():
                        errors = list(validator.iter_errors(example["value"]))
                        if errors:
                            raise ValueError(f"{method} {route} ({name}): {errors[0].message}")
                        count += 1
    schemas = spec["components"]["schemas"]
    if "Change" in schemas:
        change = OAS30WriteValidator(local_schema(spec, schemas["Change"]))
        patch = dict(description=None, statusDescription=None, summary=None, groupId=None, plannedStart=None, plannedEnd=None)
        change.validate({"type": "step.updated", "data": {"stepId": "s.1", **patch}})
        change.validate({"type": "task.updated", "data": {"description": None, "progressSummary": None,
                         "statusDescription": None, "businessCode": None, "taskContext": None, "plannedEnd": None}})
        change.validate({"type": "step.upsert", "data": {"stepId": "s_1", "title": "复核 人工"}})
        for kind in ("step.updated", "step.upsert"):
            data = {"stepId": "s1", "status": "COMPLETED", "executionDetails": [{"title": "核对"}]}
            change.validate({"type": kind, "data": data})
            for invalid in [{"status": "RUNNING"}, {"executionDetails": None}, {"executionDetails": [{}]},
                            {"executionDetails": [{"title": " "}]}, {"executionDetails": [{"title": "核对", "other": 1}]}]:
                if change.is_valid({"type": kind, "data": {**data, **invalid}}):
                    raise ValueError(f"Invalid completion details accepted: {invalid}")
        if change.is_valid({"type": "step.updated", "data": {"stepId": "非机读 ID"}}):
            raise ValueError("stepId must be a machine identifier")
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
        for bad in [{"type":"task.updated","objectId":"t","executorsChanged":True},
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
