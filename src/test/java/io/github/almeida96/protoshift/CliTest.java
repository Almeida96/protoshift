package io.github.almeida96.protoshift;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class CliTest {
    private record Result(int status, String stdout, String stderr) {}
    private Result run(String... args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int status = Main.run(args, InputStream.nullInputStream(),
                new PrintStream(stdout, true, StandardCharsets.UTF_8),
                new PrintStream(stderr, true, StandardCharsets.UTF_8));
        return new Result(status, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
    }

    @Test void missingFileIsNotABrokenContract(@TempDir Path dir) {
        Result r = run("compare", "--fail-on", "breaking", "examples/before.pb", dir.resolve("missing.pb").toString());
        assertEquals(1, r.status());
        assertTrue(r.stdout().isEmpty());
        assertTrue(r.stderr().contains("missing.pb"));
    }

    @Test void rejectsTruncatedBinaryBeforeOpeningMcp(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("invalid.pb");
        Files.write(file, new byte[]{10, 8, 65});
        var r = run("mcp", file.toString(), "examples/after.pb");
        assertEquals(1, r.status());
        assertTrue(r.stdout().isEmpty());
        assertTrue(r.stderr().contains("Invalid binary"));
    }

    @Test void badGateNameIsAnError() {
        assertEquals(1, run("compare", "--fail-on", "warn", "examples/before.pb", "examples/after.pb").status());
    }

    @Test void defaultReportLeavesGateDisabled() {
        var r = run("compare", "examples/before.pb", "examples/after.pb");
        assertEquals(0, r.status());
        assertTrue(r.stdout().contains("checkout.Order#1"));
    }
}
