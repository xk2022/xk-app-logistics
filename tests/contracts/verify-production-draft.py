import pathlib, sys, re
import yaml
from jsonschema import Draft202012Validator, FormatChecker
class UniqueLoader(yaml.SafeLoader):
    pass
def mapping(loader, node):
    result = {}
    for k,v in node.value:
        key = loader.construct_object(k)
        if key in result: raise ValueError("duplicate key: "+str(key))
        result[key] = loader.construct_object(v)
    return result
UniqueLoader.add_constructor("tag:yaml.org,2002:map", mapping)
doc = yaml.load(pathlib.Path(sys.argv[1]).read_text(), Loader=UniqueLoader)
def walk(x):
    if isinstance(x,dict):
        if "$ref" in x:
            ref=x["$ref"]
            assert ref.startswith("#/")
            target=doc
            for key in ref[2:].split("/"): target=target[key.replace("~1","/").replace("~0","~")]
        for v in x.values(): walk(v)
    elif isinstance(x,list):
        for v in x: walk(v)
walk(doc)
schemas=doc["components"]["schemas"]
for name,schema in schemas.items():
    Draft202012Validator.check_schema(schema)
    if "policyVersion" in schema.get("properties",{}):
        v=Draft202012Validator(schema["properties"]["policyVersion"])
        assert v.is_valid("draft-1")
        for bad in (" ", "", "a b", "a\n", "x"*65): assert not v.is_valid(bad), (name,bad)
assert len(doc["paths"])==5
print("PASS: YAML, local references, all component schemas, policy version checks")
# Validate every component DTO, resolving references against the original document.
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012
import copy
uri = "urn:xk:production-draft"
registry = Registry().with_resource(uri, Resource.from_contents(doc, default_specification=DRAFT202012))
def sample(s):
    if "$ref" in s:
        return sample(schemas[s["$ref"].split("/")[-1]])
    if "const" in s: return s["const"]
    if "enum" in s: return s["enum"][0]
    t=s.get("type")
    if isinstance(t,list): return None
    if t=="object": return {k:sample(s["properties"][k]) for k in s["required"]}
    if t=="array": return [sample(s["items"]) for _ in range(s.get("minItems",0))]
    if t=="integer": return s.get("minimum",0)
    if t=="boolean": return False
    if s.get("format")=="uuid": return "00000000-0000-4000-8000-000000000001"
    if s.get("format")=="date-time": return "2026-12-01T00:00:00+08:00"
    return "draft-1"
for name,schema in schemas.items():
    validator=Draft202012Validator({"$ref":uri+"#/components/schemas/"+name},registry=registry,format_checker=FormatChecker())
    payload=sample(schema)
    validator.validate(payload)
    for key in schema["required"]:
        bad=copy.deepcopy(payload); del bad[key]
        assert not validator.is_valid(bad), (name,key)
    bad=copy.deepcopy(payload); bad["unexpected"]=True
    assert not validator.is_valid(bad), name
    print("PASS DTO:",name)
try:
    from openapi_spec_validator import validate
except ImportError:
    print("NOT RUN: full OpenAPI spec validator unavailable")
    sys.exit(2)
validate(doc)
print("PASS: full OpenAPI specification")
