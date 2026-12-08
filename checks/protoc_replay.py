"""Recompile both fixtures, encode an old order, and decode it with the candidate."""
import argparse
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--protoc", default="protoc", help="protoc executable on PATH or its absolute path")
    args = parser.parse_args()
    examples = Path(__file__).resolve().parents[1] / "examples"

    def run(side, flags, data=None):
        return subprocess.run([args.protoc, "-I.", *flags, "order.proto"],
                              cwd=examples / side, input=data, stdout=subprocess.PIPE, check=True).stdout

    with tempfile.TemporaryDirectory() as directory:
        for side in ("before", "after"):
            descriptor = Path(directory, side + ".pb")
            run(side, ["--include_imports", "--descriptor_set_out=" + str(descriptor)])
            if descriptor.read_bytes() != (examples / descriptor.name).read_bytes():
                raise ValueError(f"Descriptor differs from {side}.pb. Use protoc 36.2 for byte equality.")
    wire = run("before", ["--encode=checkout.Order"], (examples / "order.textproto").read_bytes())
    old = run("before", ["--decode=checkout.Order"], wire).decode()
    new = run("after", ["--decode=checkout.Order"], wire).decode()
    assert 'customer_id: "C-127"' in old
    assert 'customer_id:' not in new and '1: "C-127"' in new
    assert 'attempts: 4' in new
    print(new.strip())


if __name__ == "__main__":
    main()
