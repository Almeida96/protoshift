package io.github.almeida96.protoshift;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WireReplayTest {
    private static FileDescriptorSet read(String side) throws Exception {
        return FileDescriptorSet.parseFrom(Files.readAllBytes(Path.of("examples", side + ".pb")));
    }

    private static Descriptors.Descriptor order(FileDescriptorSet set) throws Exception {
        return Descriptors.FileDescriptor.buildFrom(set.getFile(0), new Descriptors.FileDescriptor[0])
                .findMessageTypeByName("Order");
    }

    @Test void candidateReadsPersistedOrderButLosesTheCustomerId() throws Exception {
        var before = read("before");
        var after = read("after");
        var oldOrder = order(before);
        var newOrder = order(after);
        var stored = DynamicMessage.newBuilder(oldOrder)
                .setField(oldOrder.findFieldByNumber(1), "C-127")
                .setField(oldOrder.findFieldByNumber(2), ByteString.copyFromUtf8("OK"))
                .setField(oldOrder.findFieldByNumber(3), "loading dock")
                .setField(oldOrder.findFieldByNumber(4), 4).build().toByteArray();

        var decoded = DynamicMessage.parseFrom(newOrder, stored);
        assertEquals(0L, decoded.getField(newOrder.findFieldByNumber(1)));
        assertEquals(List.of(ByteString.copyFromUtf8("C-127")),
                decoded.getUnknownFields().getField(1).getLengthDelimitedList());
        assertEquals("OK", decoded.getField(newOrder.findFieldByNumber(2)));
        assertTrue(decoded.getUnknownFields().hasField(3));
        assertEquals(4, decoded.getField(newOrder.findFieldByNumber(4)));
        assertTrue(SchemaDiff.compare(before, after).breaking() > 0);
    }
}
