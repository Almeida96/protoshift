package io.github.almeida96.protoshift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.InvalidProtocolBufferException;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class Main {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USAGE = """
            Usage: protoshift compare [--json] [--fail-on breaking|review] BEFORE.pb AFTER.pb
                   protoshift mcp BEFORE.pb AFTER.pb
                   protoshift --version

            Export each FileDescriptorSet with protoc --include_imports --descriptor_set_out.
            Direction: new readers consuming payloads produced with the old schema.
            """;
    private Main() {}

    public static void main(String[] args) {
        var stdout = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        System.exit(run(args, System.in, stdout, System.err));
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        try {
            if (args.length == 0 || (args.length == 1 && args[0].equals("--help"))) {
                out.print(USAGE);
                return 0;
            }
            if (args.length == 1 && args[0].equals("--version")) {
                out.println("protoshift 0.1.0");
                return 0;
            }
            if (args[0].equals("mcp") && args.length == 3) {
                McpServer.run(compare(args[1], args[2]), in, out);
                return 0;
            }
            if (!args[0].equals("compare")) throw new IllegalArgumentException(USAGE.strip());
            List<String> paths = new ArrayList<>();
            boolean json = false;
            boolean pathsOnly = false;
            String gate = "";
            for (int i = 1; i < args.length; i++) {
                if (pathsOnly || !args[i].startsWith("-")) {
                    paths.add(args[i]);
                    continue;
                }
                switch (args[i]) {
                    case "--" -> pathsOnly = true;
                    case "--json" -> json = true;
                    case "--fail-on" -> {
                        if (++i >= args.length || !List.of("breaking", "review").contains(args[i])) {
                            throw new IllegalArgumentException("--fail-on expects breaking or review");
                        }
                        gate = args[i];
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
                }
            }
            if (paths.size() != 2) throw new IllegalArgumentException("Expected BEFORE.pb and AFTER.pb");
            var report = compare(paths.get(0), paths.get(1));
            if (json) {
                out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            } else {
                out.printf("New readers of old payloads: %d breaking, %d review, %d info%n",
                        report.breaking(), report.review(), report.info());
                for (var f : report.findings()) {
                    out.printf("%-8s %s  %s%n         %s%n", f.severity(), f.code(), f.subject(), f.detail());
                }
            }
            return !gate.isEmpty() && (report.breaking() > 0 || (gate.equals("review") && report.review() > 0)) ? 2 : 0;
        } catch (IOException | IllegalArgumentException ex) {
            err.println("protoshift: " + ex.getMessage());
            return 1;
        }
    }

    private static SchemaDiff.Report compare(String before, String after) throws IOException {
        return SchemaDiff.compare(load(Path.of(before)), load(Path.of(after)));
    }

    private static FileDescriptorSet load(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("Expected a descriptor file: " + path);
        try (InputStream input = Files.newInputStream(path)) {
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) throw new IOException("Descriptor exceeds 4 MiB: " + path);
            FileDescriptorSet set = FileDescriptorSet.parseFrom(data);
            if (set.getFileCount() == 0) throw new IOException("Empty descriptor set: " + path);
            return set;
        } catch (InvalidProtocolBufferException ex) {
            throw new IOException("Invalid binary FileDescriptorSet: " + path, ex);
        }
    }
}
