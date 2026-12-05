import io
import pathlib
import re
import sys

p = pathlib.Path(sys.argv[1])
raw = p.read_bytes()
had_bom = raw.startswith(b"\xef\xbb\xbf")
if had_bom:
    raw = raw[3:]
src = raw.decode("utf-8")
src = src.replace('f"{API_ROOT}/models/{model}:generateContent"', 'f"{api_root()}/models/{model}:generateContent"')
p.write_bytes(src.encode("utf-8"))
compile(src, str(p), "exec")
print(f"{p.name}: bom_stripped={had_bom} api_root_uses={src.count('api_root()')} ast=OK")
