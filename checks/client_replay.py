"""Compare the installed CLI and MCP reports using two descriptors compiled by protoc."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import subprocess

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


async def check(install):
    jar, = (install / "lib").glob("protoshift-*.jar")
    before, after = (install / "examples" / f"{side}.pb" for side in ("before", "after"))
    java = str(Path(os.environ["JAVA_HOME"], "bin", "java.exe" if os.name == "nt" else "java"))
    entry = [java, "-jar", str(jar)]
    result = subprocess.run([*entry, "compare", "--json", "--fail-on", "breaking", before, after],
                            capture_output=True, check=False)
    assert result.returncode == 2, result.stderr
    expected = json.loads(result.stdout)
    assert expected["breaking"] > 0
    same = subprocess.run([*entry, "compare", "--json", "--fail-on", "review", before, before],
                          capture_output=True, check=True)
    assert json.loads(same.stdout)["findings"] == []

    params = StdioServerParameters(command=java, args=[*entry[1:], "mcp", str(before), str(after)])
    async with stdio_client(params) as streams, ClientSession(*streams) as client:
        assert (await client.initialize()).serverInfo.name == "protoshift"
        await client.send_ping()
        tools = (await client.list_tools()).tools
        assert {tool.name for tool in tools} == {"schema_summary", "list_changes"}
        assert all(tool.annotations.readOnlyHint for tool in tools)

        async def call(name, args):
            response = await client.call_tool(name, args)
            assert not response.isError, response.content
            assert json.loads(response.content[0].text) == response.structuredContent
            return response.structuredContent

        summary = await call("schema_summary", {})
        assert summary == {k: expected[k] for k in ("direction", "breaking", "review", "info")}
        rows = []
        for i in range(len(expected["findings"])):
            page = await call("list_changes", {"limit": 1, "offset": i})
            assert page["nextOffset"] == (i + 1 if i + 1 < page["total"] else None)
            rows.extend(page["findings"])
        assert rows == expected["findings"]
        only_breaks = await call("list_changes", {"severity": "BREAKING"})
        assert only_breaks["findings"] == [row for row in rows if row["severity"] == "BREAKING"]
        assert (await client.call_tool("list_changes", {"path": "other.pb"})).isError
    print(f"Verified gate, MCP summary and all {len(rows)} paginated findings.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("install", type=Path)
    asyncio.run(check(parser.parse_args().install.resolve(strict=True)))
