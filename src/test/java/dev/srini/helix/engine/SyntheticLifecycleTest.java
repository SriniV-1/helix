package dev.srini.helix.engine;

import dev.srini.helix.io.SyntheticCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SyntheticLifecycleTest {
    @Test
    void saturatedSymbolOnlyTargetsLiveShares(@TempDir Path dir) throws IOException {
        Path path = dir.resolve("hot.itch");
        SyntheticCapture.generate(path, 1, 10_000, 42L);
        ByteBuffer input = ByteBuffer.wrap(Files.readAllBytes(path));
        ReferenceBook model = new ReferenceBook();
        while (input.hasRemaining()) {
            int len = Short.toUnsignedInt(input.getShort());
            ByteBuffer frame = input.slice(input.position(), len);
            if (frame.get(0) != 'S') {
                model.accept(frame);
            }
            input.position(input.position() + len);
        }
        assertEquals(9_999, model.messages);
    }
}
