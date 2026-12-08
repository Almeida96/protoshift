package io.github.almeida96.protoshift;

import com.google.protobuf.DescriptorProtos.*;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.*;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type.*;
import static org.junit.jupiter.api.Assertions.*;

class SchemaDiffTest {
    private static FieldDescriptorProto.Builder field(String name, int tag, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder().setName(name).setNumber(tag).setType(type).setLabel(LABEL_OPTIONAL);
    }
    private static DescriptorProto.Builder msg() { return DescriptorProto.newBuilder().setName("Order"); }
    private static FileDescriptorProto.Builder file(String name) { return FileDescriptorProto.newBuilder().setName(name).setPackage("shop").setSyntax("proto2"); }
    private static FileDescriptorSet set(FileDescriptorProto.Builder... files) {
        var input = FileDescriptorSet.newBuilder();
        for (var f : files) input.addFile(f);
        return input.build();
    }
    private static FileDescriptorSet schema(DescriptorProto.Builder message) { return set(file("orders.proto").addMessageType(message)); }
    private static SchemaDiff.Report diff(DescriptorProto.Builder old, DescriptorProto.Builder next) {
        return SchemaDiff.compare(schema(old), schema(next));
    }
    private static List<String> codes(SchemaDiff.Report report) { return report.findings().stream().map(SchemaDiff.Finding::code).toList(); }
    private static EnumValueDescriptorProto.Builder val(String name, int number) { return EnumValueDescriptorProto.newBuilder().setName(name).setNumber(number); }

    @Test void addingOptionalFieldsAndWideningSignedIntegersPreservesOldValues() {
        var old = msg().addField(field("count",1,TYPE_INT32));
        var next = msg().addField(field("memo",2,TYPE_STRING)).addField(field("count",1,TYPE_INT64));
        var report = diff(old, next);
        assertEquals(List.of("FIELD_TYPE_CHANGED"), codes(report));
        assertEquals(0, report.breaking());
        assertEquals(0, report.review());
        assertEquals(1, report.info());
        assertEquals(2, diff(next, old).review()); // Narrowing plus removal of memo.
    }
    @Test void reorderAndPackedOptionChangesAreTransparentToReaders() {
        var repeated = field("values",2,TYPE_INT32).setLabel(LABEL_REPEATED);
        var old = msg().addField(field("id",1,TYPE_BYTES)).addField(repeated);
        repeated.setOptions(FieldOptions.newBuilder().setPacked(true));
        var next = msg().addField(repeated).addField(field("id",1,TYPE_BYTES));
        assertTrue(diff(old, next).findings().isEmpty());
    }
    @Test void proto2RequiredChangesAreDirectional() {
        var old = msg().addField(field("id",1,TYPE_STRING));
        var next = msg().addField(field("id",1,TYPE_STRING).setLabel(LABEL_REQUIRED))
                .addField(field("price",2,TYPE_FLOAT).setLabel(LABEL_REQUIRED));
        var report = diff(old,next);
        assertEquals(List.of("NOW_REQUIRED","REQUIRED_ADDED"), codes(report));
        assertEquals(2,report.breaking());
        assertEquals(0,diff(next,old).breaking());
    }
    @Test void changingSemanticTypeOnSameWireRequiresReview() {
        var old = msg().addField(field("text",1,TYPE_BYTES)).addField(field("flag",2,TYPE_INT32));
        var next = msg().addField(field("text",1,TYPE_STRING)).addField(field("flag",2,TYPE_BOOL));
        assertEquals(2,diff(old,next).review());
    }
    @Test void oldReadersAndCandidateReadersObserveLossOfMismatchedWireType() throws Exception {
        var first = file("before.proto").addMessageType(msg().addField(field("count",1,TYPE_INT32)));
        var second = file("after.proto").addMessageType(msg().addField(field("count",1,TYPE_FIXED32)));
        var old = FileDescriptor.buildFrom(first.build(),new FileDescriptor[0]).getMessageTypes().get(0);
        var next = FileDescriptor.buildFrom(second.build(),new FileDescriptor[0]).getMessageTypes().get(0);
        var wire = DynamicMessage.newBuilder(old).setField(old.findFieldByNumber(1), 57).build().toByteArray();
        var decoded = DynamicMessage.parseFrom(next, wire);
        assertFalse(decoded.hasField(next.findFieldByNumber(1)));
        assertEquals(List.of(57L),decoded.getUnknownFields().getField(1).getVarintList());
        assertEquals(List.of("WIRE_TYPE_CHANGED"),codes(SchemaDiff.compare(set(first),set(second))));
    }
    @Test void dataWithTwoIndependentFieldsLosesOneWhenMergedIntoOneof() throws Exception {
        var a = field("a",1,TYPE_INT32);
        var b = field("b",2,TYPE_INT32);
        var before = msg().addField(a).addField(b);
        var after = msg().addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
                .addField(a.setOneofIndex(0)).addField(b.setOneofIndex(0));
        var old = FileDescriptor.buildFrom(schema(before).getFile(0),new FileDescriptor[0]).getMessageTypes().get(0);
        var next = FileDescriptor.buildFrom(schema(after).getFile(0),new FileDescriptor[0]).getMessageTypes().get(0);
        var bytes = DynamicMessage.newBuilder(old).setField(old.findFieldByNumber(1), 8)
                .setField(old.findFieldByNumber(2), 9).build().toByteArray();
        assertEquals(1,DynamicMessage.parseFrom(next,bytes).getAllFields().size());
        assertEquals(List.of("ONEOF_COLLISION"),codes(diff(before,after)));
        assertEquals(0,diff(after,before).breaking());
        var renamed = after.clone().setOneofDecl(0,OneofDescriptorProto.newBuilder().setName("renamed"));
        assertTrue(diff(after,renamed).findings().isEmpty());
    }
    @Test void aNewOneofContainingOneOldMemberAndOneNewMemberIsSafe() {
        var a = field("a",1,TYPE_INT32);
        var old = msg().addField(a);
        var next = msg().addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
                .addField(a.setOneofIndex(0)).addField(field("b",2,TYPE_STRING).setOneofIndex(0));
        assertTrue(diff(old,next).findings().isEmpty());
    }
    @Test void renamesAndRenumberingHaveDistinctSeverity() {
        var old = msg().addField(field("order_id",1,TYPE_STRING));
        var renamed = msg().addField(field("customer_id",1,TYPE_STRING));
        assertEquals(List.of("TAG_NAME_CHANGED"),codes(diff(old,renamed)));
        var moved = msg().addField(field("order_id",2,TYPE_STRING));
        assertEquals(1,diff(old,moved).breaking());
    }
    @Test void removalRespectsHalfOpenNumericReservations() {
        var old = msg().addField(field("a",1,TYPE_BOOL)).addField(field("b",2,TYPE_BOOL));
        var next = msg().addReservedRange(DescriptorProto.ReservedRange.newBuilder().setStart(1).setEnd(2));
        assertEquals(List.of("FIELD_REMOVED_RESERVED","FIELD_REMOVED_UNRESERVED"),codes(diff(old,next)));
        assertEquals(List.of("RESERVATION_REUSED"),codes(diff(next,old)));
    }
    @Test void repeatedCanLoseEarlierValuesAndAbsentDefaultsCanChange() {
        var old = msg().addField(field("counts",1,TYPE_INT32).setLabel(LABEL_REPEATED))
                .addField(field("currency",2,TYPE_STRING).setDefaultValue("USD"));
        var next = msg().addField(field("counts",1,TYPE_INT32)).addField(field("currency",2,TYPE_STRING).setDefaultValue("EUR"));
        assertEquals(List.of("REPEATED_TO_SINGULAR","DEFAULT_CHANGED"),codes(diff(old,next)));
    }
    @Test void proto3OptionalSyntheticOneofRepresentsPresence() {
        var base = file("p.proto").setSyntax("proto3");
        var old = msg().addField(field("id",1,TYPE_INT32));
        var optional = msg().addOneofDecl(OneofDescriptorProto.newBuilder().setName("_id"))
                .addField(field("id",1,TYPE_INT32).setOneofIndex(0).setProto3Optional(true));
        assertEquals(List.of("PRESENCE_CHANGED"), codes(SchemaDiff.compare(set(base.clone().addMessageType(old)),set(base.addMessageType(optional)))));
    }
    @Test void enumsAndMessagesAreIndexedAcrossNestedTypes() {
        var prior = EnumDescriptorProto.newBuilder().setName("State").addValue(val("UNKNOWN",0)).addValue(val("OPEN",1));
        var next = prior.clone().setValue(1,val("OPEN",2));
        var old = msg().addNestedType(DescriptorProto.newBuilder().setName("Item").addEnumType(prior));
        var current = msg().addNestedType(DescriptorProto.newBuilder().setName("Item").addEnumType(next));
        var f = diff(old,current).findings().get(0);
        assertEquals("shop.Order.Item.State.OPEN",f.subject());
        assertEquals("ENUM_VALUE_RENUMBERED",f.code());
    }
    @Test void enumWideningIsSafeAndDropIsReported() {
        var prior = EnumDescriptorProto.newBuilder().setName("State").addValue(val("UNKNOWN",0));
        var next = prior.clone().addValue(val("OPEN",1));
        var old = msg().addEnumType(prior);
        var current = msg().addEnumType(next);
        assertEquals(0,diff(old,current).findings().size());
        assertEquals(List.of("ENUM_VALUE_REMOVED"),codes(diff(current,old)));
    }
    @Test void reusingAFencedEnumNumberAtTheInclusiveEndIsFlagged() {
        var base = EnumDescriptorProto.newBuilder().setName("State").addValue(val("UNKNOWN",0));
        var prior = base.clone().addReservedRange(EnumDescriptorProto.EnumReservedRange.newBuilder().setStart(2).setEnd(4))
                .addReservedName("RETIRED");
        var next = base.clone().addValue(val("NEW",4)).addValue(val("RETIRED",5));
        assertEquals(List.of("ENUM_RESERVATION_REUSED", "ENUM_RESERVATION_REUSED"),
                codes(diff(msg().addEnumType(prior),msg().addEnumType(next))));
    }
    @Test void explicitEntryMessagesChangingToMapsCanCollapseDuplicateKeys() {
        var entry = DescriptorProto.newBuilder().setName("LabelsEntry")
                .addField(field("key",1,TYPE_STRING)).addField(field("value",2,TYPE_INT32));
        var old = msg().addField(field("labels",1,TYPE_MESSAGE).setTypeName(".shop.Order.LabelsEntry").setLabel(LABEL_REPEATED)).addNestedType(entry);
        var next = old.clone().setNestedType(0,entry.setOptions(MessageOptions.newBuilder().setMapEntry(true)));
        assertEquals(List.of("MAP_SEMANTICS_CHANGED"),codes(diff(old,next)));
    }
    @Test void linkerUsesNamesNotInputFileOrder() {
        var shared = file("shared.proto").addMessageType(DescriptorProto.newBuilder().setName("Item"));
        var consumer = file("order.proto").addDependency("shared.proto").addMessageType(msg().addField(field("item",1,TYPE_MESSAGE).setTypeName(".shop.Item")));
        var report = SchemaDiff.compare(set(consumer,shared), set(shared,consumer));
        assertTrue(report.findings().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> SchemaDiff.compare(set(consumer), set(shared,consumer)));
    }
    @Test void conflictAcrossIndependentFilesIsRejected() {
        var prior = set(file("a.proto").addMessageType(msg()), file("b.proto").addMessageType(msg()));
        assertThrows(IllegalArgumentException.class,() -> SchemaDiff.compare(prior,prior));
    }
    @Test void emptyUnsupportedAndCorruptSchemasDoNotPass() {
        var valid = schema(msg());
        var badTag = schema(msg().addField(field("bad",19002,TYPE_STRING)));
        var extensions = schema(msg().addExtensionRange(DescriptorProto.ExtensionRange.newBuilder().setStart(100).setEnd(500)));
        var loop = set(file("a.proto").addDependency("b.proto"),file("b.proto").addDependency("a.proto"));
        for (var invalid : List.of(FileDescriptorSet.getDefaultInstance(),badTag,extensions,loop,set(file("x.proto").setSyntax("editions")))) {
            assertThrows(IllegalArgumentException.class,() -> SchemaDiff.compare(valid,invalid));
        }
    }
}
