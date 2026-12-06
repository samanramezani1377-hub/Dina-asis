#!/usr/bin/env python3
"""Extract the exact raw GBNF literal used by DinaAgentEngine.reviewerJsonGrammar."""
import pathlib
import re
import sys
import textwrap

source = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
match = re.search(
    r'private fun reviewerJsonGrammar\(\)\s*=\s*"""(.*?)"""\.trimIndent\(\)',
    source,
    flags=re.DOTALL,
)
if not match:
    raise SystemExit("FAIL: reviewerJsonGrammar() raw string was not found")

grammar = textwrap.dedent(match.group(1)).strip() + "\n"
if not grammar.strip():
    raise SystemExit("FAIL: extracted reviewer grammar is empty")

output = pathlib.Path(sys.argv[2])
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(grammar, encoding="utf-8")
print(f"Extracted exact reviewer GBNF: {len(grammar.encode('utf-8'))} bytes -> {output}")
