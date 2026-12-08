package io.github.almeida96.protoshift;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.google.protobuf.Descriptors.FileDescriptor;

import java.util.*;

public final class SchemaDiff {
    private SchemaDiff() {}

    public record Finding(String severity, String code, String subject, String detail) {}
    public record Report(String direction, int breaking, int review, int info, List<Finding> findings) {}
    private static final String BREAKING = "BREAKING", REVIEW = "REVIEW", INFO = "INFO";
    private static final int MAX_FILES = 1024, MAX_IMPORT_DEPTH = 100;

    /** Compares old producers' binary messages with candidate readers of the same full name. */
    public static Report compare(FileDescriptorSet before, FileDescriptorSet after) {
        Index old = new Index(before, "baseline");
        Index next = new Index(after, "candidate");
        List<Finding> findings = new ArrayList<>();
        old.messages.forEach((name, message) -> {
            Descriptor current = next.messages.get(name);
            if (current == null) {
                findings.add(new Finding(BREAKING, "MESSAGE_REMOVED", name, "No candidate message exists under this full name."));
            } else {
                compareMessage(message, current, findings);
            }
        });
        old.enums.forEach((name, type) -> {
            EnumDescriptor current = next.enums.get(name);
            if (current == null) {
                findings.add(new Finding(REVIEW, "ENUM_REMOVED", name, "The candidate no longer declares this enum."));
            } else {
                compareEnum(type, current, findings);
            }
        });
        findings.sort(Comparator.comparing(Finding::subject).thenComparing(Finding::code));
        int breaking = 0, review = 0;
        for (Finding f : findings) {
            if (f.severity.equals(BREAKING)) breaking++;
            if (f.severity.equals(REVIEW)) review++;
        }
        return new Report("NEW_READS_OLD", breaking, review, findings.size() - breaking - review, List.copyOf(findings));
    }

    private static void compareMessage(Descriptor old, Descriptor next, List<Finding> out) {
        if (old.getOptions().getMapEntry() != next.getOptions().getMapEntry()) {
            out.add(new Finding(REVIEW, "MAP_SEMANTICS_CHANGED", old.getFullName(),
                    "Map readers can reorder entries and collapse duplicate keys."));
        }
        for (FieldDescriptor field : old.getFields()) {
            String subject = subject(old, field.getNumber());
            FieldDescriptor sameName = next.findFieldByName(field.getName());
            if (sameName != null && sameName.getNumber() != field.getNumber()) {
                out.add(new Finding(BREAKING, "FIELD_RENUMBERED", subject, field.getName() + " moved to tag "
                        + sameName.getNumber() + ". Old writers still encode tag " + field.getNumber() + "."));
            }
            FieldDescriptor current = next.findFieldByNumber(field.getNumber());
            if (current == null) {
                boolean reserved = next.isReservedNumber(field.getNumber());
                out.add(new Finding(reserved ? INFO : REVIEW, reserved ? "FIELD_REMOVED_RESERVED" : "FIELD_REMOVED_UNRESERVED",
                        subject, field.getName() + " becomes unknown to the candidate reader. "
                                + (reserved ? "Its tag is reserved." : "Reserve its tag to prevent later reuse.")));
            } else {
                compareField(field, current, subject, out);
            }
        }
        for (FieldDescriptor field : next.getFields()) {
            if (old.findFieldByNumber(field.getNumber()) != null) continue;
            String subject = subject(old, field.getNumber());
            if (field.isRequired()) {
                out.add(new Finding(BREAKING, "REQUIRED_ADDED", subject, "Old writers cannot supply newly required field " + field.getName() + "."));
            }
            if (old.isReservedNumber(field.getNumber()) || old.isReservedName(field.getName())) {
                out.add(new Finding(REVIEW, "RESERVATION_REUSED", subject, field.getName() + " uses a name or tag reserved by the baseline."));
            }
        }

        // Compare old co-occurrence, not oneof names or indexes. Two old tags from a single
        // oneof could not both be active; merging independent groups can discard a value.
        for (var group : next.getOneofs()) {
            Set<String> sources = new HashSet<>();
            List<Integer> tags = new ArrayList<>();
            for (FieldDescriptor field : group.getFields()) {
                FieldDescriptor prior = old.findFieldByNumber(field.getNumber());
                if (prior == null) continue;
                var oldGroup = prior.getRealContainingOneof();
                sources.add(oldGroup == null ? "#" + prior.getNumber() : oldGroup.getName());
                tags.add(field.getNumber());
            }
            if (sources.size() > 1) {
                Collections.sort(tags);
                out.add(new Finding(BREAKING, "ONEOF_COLLISION", next.getFullName() + "." + group.getName(),
                        "Tags " + tags + " could coexist in old data. The new oneof keeps only the last member read."));
            }
        }
    }

    private static String subject(Descriptor descriptor, int number) {
        return descriptor.getFullName() + "#" + number;
    }

    private static void compareField(FieldDescriptor old, FieldDescriptor next, String subject, List<Finding> out) {
        if (!old.getName().equals(next.getName())) {
            out.add(new Finding(REVIEW, "TAG_NAME_CHANGED", subject, "Tag " + old.getNumber() + " changed from "
                    + old.getName() + " to " + next.getName() + ". A binary rename can also indicate an unrelated field reusing the tag."));
        }
        if (!old.isRequired() && next.isRequired()) {
            out.add(new Finding(BREAKING, "NOW_REQUIRED", subject, "Old messages may omit " + old.getName() + ". The candidate requires it."));
        }
        if (old.isRepeated() && !next.isRepeated()) {
            out.add(new Finding(BREAKING, "REPEATED_TO_SINGULAR", subject,
                    "Old messages can contain multiple values. A singular field cannot preserve the full sequence."));
        } else if (!old.isRepeated() && next.isRepeated()) {
            out.add(new Finding(REVIEW, "SINGULAR_TO_REPEATED", subject,
                    "Review candidate assumptions about empty lists and one-element lists."));
        } else if (old.hasPresence() != next.hasPresence()) {
            out.add(new Finding(REVIEW, "PRESENCE_CHANGED", subject, "Explicit presence changed from " + old.hasPresence()
                    + " to " + next.hasPresence() + ". Check handling of absent and explicitly default-valued fields."));
        }
        if (old.getType() != next.getType()) {
            Type from = old.getType(), to = next.getType();
            boolean sameWire = wire(from) == wire(to);
            boolean widening = (from == Type.INT32 && to == Type.INT64) || (from == Type.UINT32 && (to == Type.UINT64 || to == Type.INT64))
                    || (from == Type.SINT32 && to == Type.SINT64);
            String reason = widening ? "Historical scalar values fit the candidate type." : sameWire
                    ? "The outer wire encoding matches. Decoded values or nested payload interpretation may differ."
                    : "The scalar wire representation changed. Old field data may be skipped or decoded incorrectly.";
            out.add(new Finding(widening ? INFO : sameWire ? REVIEW : BREAKING,
                    sameWire ? "FIELD_TYPE_CHANGED" : "WIRE_TYPE_CHANGED", subject, from + " → " + to + ". " + reason));
        } else if (!Objects.equals(typeReference(old), typeReference(next))) {
            out.add(new Finding(REVIEW, "REFERENCED_TYPE_CHANGED", subject, "Payload type changed from "
                    + typeReference(old) + " to " + typeReference(next) + ". Verify meaning of encoded fields or enum numbers."));
        }
        if (!old.toProto().getDefaultValue().equals(next.toProto().getDefaultValue())) {
            out.add(new Finding(REVIEW, "DEFAULT_CHANGED", subject, "The declared default changed. Review candidate reads of absent fields."));
        }
    }

    private static String typeReference(FieldDescriptor field) {
        return switch (field.getType()) {
            case MESSAGE -> field.getMessageType().getFullName();
            case ENUM -> field.getEnumType().getFullName();
            default -> null;
        };
    }

    private static int wire(Type type) {
        return switch (type) {
            case INT32, UINT32, SINT32, INT64, UINT64, SINT64, BOOL, ENUM -> 0;
            case FIXED64, SFIXED64, DOUBLE -> 1;
            case STRING, BYTES, MESSAGE -> 2;
            case FIXED32, SFIXED32, FLOAT -> 5;
            default -> throw new IllegalArgumentException("Unsupported field type " + type);
        };
    }

    private static void compareEnum(EnumDescriptor old, EnumDescriptor next, List<Finding> out) {
        if (isProto3(old.getFile()) != isProto3(next.getFile())) {
            out.add(new Finding(REVIEW, "ENUM_OPENNESS_CHANGED", old.getFullName(),
                    "Proto2 and proto3 readers handle unrecognized enum numbers differently."));
        }
        if (old.getValues().get(0).getNumber() != next.getValues().get(0).getNumber()) {
            out.add(new Finding(REVIEW, "ENUM_DEFAULT_CHANGED", old.getFullName(),
                    "The first declared number changed. Absent fields with an implicit enum default can read differently."));
        }
        for (EnumValueDescriptor value : old.getValues()) {
            var byName = next.findValueByName(value.getName());
            String subject = old.getFullName() + "." + value.getName();
            if (byName != null && byName.getNumber() != value.getNumber()) {
                out.add(new Finding(BREAKING, "ENUM_VALUE_RENUMBERED", subject,
                        "Old writers encode " + value.getNumber() + " for this name. The candidate assigns " + byName.getNumber() + "."));
            } else if (byName == null) {
                var byNumber = next.findValueByNumber(value.getNumber());
                out.add(new Finding(REVIEW, byNumber == null ? "ENUM_VALUE_REMOVED" : "ENUM_NAME_CHANGED", subject,
                        byNumber == null ? "Old value " + value.getNumber() + " is no longer declared."
                                : "Old value " + value.getNumber() + " is now known as " + byNumber.getName() + "."));
            }
        }
        for (EnumValueDescriptor value : next.getValues()) {
            if (old.isReservedName(value.getName()) || old.isReservedNumber(value.getNumber())) {
                out.add(new Finding(REVIEW, "ENUM_RESERVATION_REUSED", next.getFullName() + "." + value.getName(),
                        "The candidate assigns a name or number reserved by the baseline (value " + value.getNumber() + ")."));
            }
        }
    }

    private static boolean isProto3(FileDescriptor file) { return file.toProto().getSyntax().equals("proto3"); }

    private static final class Index {
        final Map<String, Descriptor> messages = new HashMap<>();
        final Map<String, EnumDescriptor> enums = new HashMap<>();
        final Map<String, FileDescriptorProto> files = new HashMap<>();
        final Map<String, FileDescriptor> built = new HashMap<>();
        final Set<String> active = new HashSet<>();
        final String side;

        Index(FileDescriptorSet set, String side) {
            this.side = side;
            if (set == null || set.getFileCount() < 1 || set.getFileCount() > MAX_FILES) {
                throw invalid("expected 1 to " + MAX_FILES + " descriptor files");
            }
            for (FileDescriptorProto file : set.getFileList()) {
                if (file.getName().isBlank() || files.putIfAbsent(file.getName(), file) != null) {
                    throw invalid("missing or duplicate file name: " + file.getName());
                }
                if (!Set.of("", "proto2", "proto3").contains(file.getSyntax())) throw invalid("unsupported syntax in " + file.getName());
                if (file.getExtensionCount() != 0) throw invalid("extension declarations are outside scope: " + file.getName());
            }
            for (String name : files.keySet()) link(name);
            if (messages.isEmpty() && enums.isEmpty()) throw invalid("no message or enum declarations to compare");
        }

        private FileDescriptor link(String name) {
            if (built.containsKey(name)) return built.get(name);
            if (active.size() >= MAX_IMPORT_DEPTH || !active.add(name)) throw invalid("cyclic or excessively deep imports at " + name);
            FileDescriptorProto file = files.get(name);
            if (file == null) throw invalid("missing import " + name + "; generate with protoc --include_imports");
            FileDescriptor[] imports = file.getDependencyList().stream().map(this::link).toArray(FileDescriptor[]::new);
            try {
                FileDescriptor linked = FileDescriptor.buildFrom(file, imports);
                for (Descriptor message : linked.getMessageTypes()) indexMessage(message, 0);
                for (EnumDescriptor type : linked.getEnumTypes()) indexEnum(type);
                built.put(name, linked);
                active.remove(name);
                return linked;
            } catch (Descriptors.DescriptorValidationException | IndexOutOfBoundsException ex) {
                throw invalid("invalid descriptor " + name + ": " + ex.getMessage());
            }
        }

        private void indexMessage(Descriptor message, int depth) {
            if (depth > 100) throw invalid("excessive message nesting: " + message.getFullName());
            String name = message.getFullName();
            if (enums.containsKey(name) || messages.putIfAbsent(name, message) != null) throw invalid("duplicate type: " + name);
            DescriptorProto raw = message.toProto();
            if (raw.getExtensionCount() != 0 || raw.getExtensionRangeCount() != 0 || raw.getOptions().getMessageSetWireFormat()) {
                throw invalid("extensions and MessageSet are outside scope: " + name);
            }
            Set<Integer> numbers = new HashSet<>();
            Set<String> names = new HashSet<>();
            for (FieldDescriptor field : message.getFields()) {
                int number = field.getNumber();
                if (!numbers.add(number) || !names.add(field.getName()) || !field.toProto().hasLabel()
                        || number <= 0 || number > 536870911 || (number >= 19000 && number <= 19999)
                        || message.isReservedNumber(number) || message.isReservedName(field.getName())) {
                    throw invalid("invalid, duplicate or reserved field at " + name + "#" + number);
                }
                if (field.getType() == Type.GROUP || field.toProto().hasExtendee()) throw invalid("unsupported group or extension: " + field.getFullName());
                if (field.isRequired() && isProto3(message.getFile())) throw invalid("required field in proto3: " + field.getFullName());
            }
            for (Descriptor nested : message.getNestedTypes()) indexMessage(nested, depth + 1);
            for (EnumDescriptor type : message.getEnumTypes()) indexEnum(type);
        }

        private void indexEnum(EnumDescriptor type) {
            String name = type.getFullName();
            if (messages.containsKey(name) || enums.putIfAbsent(name, type) != null) throw invalid("duplicate type: " + name);
            if (type.getValues().isEmpty()) throw invalid("empty enum: " + name);
            if (isProto3(type.getFile()) && type.getValues().get(0).getNumber() != 0) throw invalid("proto3 enum must begin at zero: " + name);
            Set<Integer> numbers = new HashSet<>();
            for (EnumValueDescriptor value : type.getValues()) {
                if (type.isReservedNumber(value.getNumber()) || type.isReservedName(value.getName())) {
                    throw invalid("reserved enum name or number: " + value.getFullName());
                }
                if (!numbers.add(value.getNumber()) && !type.getOptions().getAllowAlias()) throw invalid("enum alias without allow_alias: " + name);
            }
        }

        private IllegalArgumentException invalid(String detail) { return new IllegalArgumentException(side + ": " + detail); }
    }
}
