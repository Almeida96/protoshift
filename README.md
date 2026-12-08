# ProtoShift

A candidate schema can parse an old Protobuf message and still read the wrong customer ID. ProtoShift compares two compiled descriptor sets and flags changes to how the new reader interprets stored data. Each finding has a severity, a stable rule code, a message or field identifier, and a reason. Use the CLI for a migration review or CI gate, or let an MCP agent query the same report.

## Run the example

Extract [protoshift-0.1.0.zip](https://github.com/Almeida96/protoshift/releases/download/v0.1.0/protoshift-0.1.0.zip) and run this from the extracted directory with Java 17 or later:

```sh
java -jar lib/protoshift-0.1.0.jar compare examples/before.pb examples/after.pb
```

The ZIP includes the libraries and compiled examples. Keep the JARs together in `lib/`. The checkout example produces three findings:

| Tag | Old field → new field | Severity | Effect on existing orders |
| --- | --- | --- | --- |
| `checkout.Order#1` | `string customer_id` → `uint64 customer_id` | BREAKING | The reader skips the old encoding. Its typed accessor returns zero. |
| `checkout.Order#2` | `bytes receipt` → `string receipt` | REVIEW | Text such as `OK` survives. Audit historical receipts for arbitrary bytes before switching to UTF-8 text. |
| `checkout.Order#3` | `warehouse_note` removed and its tag reserved | INFO | Old values become unknown fields. The reservation prevents accidental reuse. |

The example includes an old order with ID `C-127`. A runtime test serializes it with the baseline schema and reads the bytes with the candidate. Tag 1 still contains `C-127` in the unknown-field set, while the new numeric field reads as zero. To migrate an ID like this, use a new tag for the numeric field and plan how to translate historical IDs.

## Compare your schemas

Generate each descriptor set from its own source revision. Include the transitive imports. Add additional root files to the end of each command if your release contains several independent contracts.

```sh
protoc -I old/proto --include_imports --descriptor_set_out=before.pb old/proto/order.proto
protoc -I new/proto --include_imports --descriptor_set_out=after.pb new/proto/order.proto
java -jar lib/protoshift-0.1.0.jar compare --json --fail-on breaking before.pb after.pb
```

The direction is **new readers consuming old data**. Reversing the files answers a different rollout question. ProtoShift matches types by fully qualified name and fields by tag. It checks field renumbering, wire types, required fields, presence, repeated fields, oneof collisions, enum numbers and tag reservations. Results include nested types and declarations in imported files.

The default command exits 0 after a successful comparison. `--fail-on breaking` exits 2 for a breaking finding. `--fail-on review` exits 2 for either a review or a breaking finding. Both gates write the complete report. Exit 1 indicates invalid input or usage. A REVIEW finding calls for a decision about actual data, such as whether all historical byte strings contain valid UTF-8.

## Query a report over MCP

Start the local stdio server with the two files to compare. Use absolute paths in your client's configuration and make Java available to the client:

```json
{
  "mcpServers": {
    "protoshift": {
      "command": "java",
      "args": ["-jar", "/opt/protoshift/lib/protoshift-0.1.0.jar", "mcp",
               "/work/contracts/before.pb", "/work/contracts/after.pb"]
    }
  }
}
```

For example, ask: **“Which checkout fields could read differently after our migration? Show the tag and rule behind each finding.”**

- `schema_summary` returns the comparison direction and severity counts.
- `list_changes` returns findings and a `nextOffset` cursor. Filter with `severity` or `subjectPrefix`, and set `limit` from 1 to 100. An offset of zero starts the first page.

The server reads both files at startup. Restart it to compare another pair or refresh a report. Tool calls accept filters and pagination only. MCP 2025-06-18 and 2025-11-25 clients get structured JSON alongside the text representation. The server also supports 2025-03-26 clients through JSON text.

## Scope

Use complete, compiler-generated proto2 or proto3 descriptors, up to 4 MiB each. Missing imports and unsupported groups, extension declarations/ranges, MessageSet and Editions produce an input error. A schema that imports a descriptor containing extension ranges is also outside this release's scope.

The comparison covers binary message and enum changes. RPC endpoints, JSON names, generated client APIs and application-level invariants need separate review. For example, adding an ordinary optional field produces no finding, even if a new business rule expects it on every order. The [Protobuf guide to updating a message type](https://protobuf.dev/programming-guides/proto3/#updating) explains the wire-format rules.

## Build and verify

From a source checkout, use a JDK 17:

```sh
./gradlew test installDist distZip
```

On Windows use `gradlew.bat`. The tests include an actual binary write/read using Protobuf's dynamic runtime. To reproduce the example independently with `protoc` 36.2, run `python checks/protoc_replay.py` with the compiler on your PATH. It recompiles both descriptor sets, verifies them against the shipped fixtures and prints the old order decoded with the new schema. CI also compares the CLI results against paginated calls from the official Python MCP client. [Verification workflow](.github/workflows/verify.yml)
