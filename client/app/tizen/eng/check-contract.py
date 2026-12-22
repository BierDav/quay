#!/usr/bin/env python3
"""Compares what the API tests (tests/Api) exchanged with api/openapi.yaml.

  check-contract.py requests.jsonl    needs pyyaml and jsonschema

The fake server's answers must have the documented shape, else the tests would prove nothing, and every request the client
sent must be one the documented server accepts: known query parameters of the right type, and a valid body.
"""
import json
import re
import sys
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator, FormatChecker

TIZEN = Path(__file__).resolve().parent.parent
RESPONSES = TIZEN / "tests/Api/responses"
# In the server's code (server/internal/api/connect.go), but not in the document.
UNDOCUMENTED = {"connectSocket"}

document = yaml.safe_load((TIZEN.parents[2] / "api/openapi.yaml").read_text())
operations = {o["operationId"]: (path, method, o) for path, methods in document["paths"].items()
              for method, o in methods.items() if isinstance(o, dict) and "operationId" in o}
problems = []


def check(schema, value, where):
    validator = Draft202012Validator({**schema, "components": document["components"]}, format_checker=FormatChecker())
    for error in validator.iter_errors(value):
        problems.append(f"{where}: {error.json_path}: {error.message}")


def from_text(schema, text):
    """The value a query parameter stands for, as the server reads it; the text itself if it is none."""
    kind = schema.get("type")
    kinds = kind if isinstance(kind, list) else [kind]
    if "boolean" in kinds and text in ("true", "false"):
        return text == "true"
    if "integer" in kinds and re.fullmatch(r"-?\d+", text):
        return int(text)
    if "number" in kinds and re.fullmatch(r"-?\d+(\.\d+)?([eE][-+]?\d+)?", text):
        return float(text)
    return text


for file in sorted(RESPONSES.glob("*.json")):
    operation = operations[file.name.split(".")[0]][2]
    status = next(code for code in operation["responses"] if code.startswith("2"))
    check(operation["responses"][status]["content"]["application/json"]["schema"], json.loads(file.read_text()), file.name)

requests = [json.loads(line) for line in Path(sys.argv[1]).read_text().splitlines()]
for number, request in enumerate(requests, 1):
    name, where = request["operation"], f"request {number}, {request['operation']}"
    if name in UNDOCUMENTED:
        continue
    if name not in operations:
        problems.append(f"{where}: {request['method']} {request['path']} is not in the document")
        continue
    path, method, operation = operations[name]
    if method.upper() != request["method"] or not re.fullmatch(re.sub(r"\{\w+\}", "[^/]+", path), request["path"]):
        problems.append(f"{where}: {request['method']} {request['path']} should be {method.upper()} {path}")
    known = {p["name"]: p for p in operation.get("parameters", []) if p["in"] == "query"}
    for key, text in request["query"].items():
        if key in known:
            check(known[key]["schema"], from_text(known[key]["schema"], text), f"{where}, query {key}={text}")
        else:
            problems.append(f"{where}: unknown query parameter {key}")
    problems += [f"{where}: query parameter {key} is missing"
                 for key, p in known.items() if p.get("required") and key not in request["query"]]
    body = operation.get("requestBody")
    if body and request["body"]:
        if not request["headers"].get("Content-Type", "").startswith("application/json"):
            problems.append(f"{where}: Content-Type is {request['headers'].get('Content-Type')}")
        check(body["content"]["application/json"]["schema"], json.loads(request["body"]), where)
    elif body and body.get("required"):
        problems.append(f"{where}: no body")

print("\n".join(problems) or f"{len(requests)} requests and the canned responses match api/openapi.yaml")
sys.exit(1 if problems or not requests else 0)
