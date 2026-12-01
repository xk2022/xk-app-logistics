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
try:
    from openapi_spec_validator import validate
except ImportError:
    print("NOT RUN: full OpenAPI spec validator unavailable")
    sys.exit(2)
validate(doc)
print("PASS: full OpenAPI specification")
