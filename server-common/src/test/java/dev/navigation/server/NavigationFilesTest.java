package dev.navigation.server;

import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Snapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NavigationFilesTest {
    @TempDir
    Path directory;

    @Test
    void revisionSurvivesRestart() throws IOException {
        var files = new NavigationFiles(directory, ignored -> {});
        files.load();
        var snapshot = new Snapshot(23, NavigationData.empty().pages(), List.of());
        files.save(snapshot);
        assertEquals(snapshot, new NavigationFiles(directory, ignored -> {}).load().snapshot());
    }

    @Test
    void unsupportedSchemaIsPreserved() throws IOException {
        var files = new NavigationFiles(directory, ignored -> {});
        files.load();
        var contents = "{\"schemaVersion\":2,\"revision\":5,\"pages\":[],\"destinations\":[]}";
        var data = directory.resolve("data.json");
        Files.writeString(data, contents);
        assertThrows(IOException.class, files::load);
        assertEquals(contents, Files.readString(data));
    }

    @Test
    void missingDataStartsWithTheDefaultSnapshot() throws IOException {
        assertEquals(NavigationData.empty(), new NavigationFiles(directory, ignored -> {}).load().snapshot());
    }
}
