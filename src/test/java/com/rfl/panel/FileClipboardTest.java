package com.rfl.panel;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;

import org.junit.Test;

public class FileClipboardTest
{
    @Test
    public void offersTheFileOnlyAsAFileList() throws Exception
    {
        File file = new File("rfl-history.txt");
        FileClipboard.FileSelection selection = new FileClipboard.FileSelection(file);
        assertArrayEquals(new DataFlavor[] { DataFlavor.javaFileListFlavor }, selection.getTransferDataFlavors());
        assertEquals(Collections.singletonList(file), selection.getTransferData(DataFlavor.javaFileListFlavor));
        // Text is not offered, so Discord can't paste the over-long blob as a message instead.
        assertFalse(selection.isDataFlavorSupported(DataFlavor.stringFlavor));
    }

    @Test(expected = UnsupportedFlavorException.class)
    public void refusesText() throws Exception
    {
        new FileClipboard.FileSelection(new File("a.txt")).getTransferData(DataFlavor.stringFlavor);
    }

    @Test
    public void savesTheHistoryFileNamedByLocalTime() throws Exception
    {
        Path dir = Files.createTempDirectory("rfl-history").resolve("history");
        long at = LocalDateTime.of(2026, 12, 18, 17, 5, 9).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Path file = RflPanelController.saveHistoryFile(dir, "RFL1:abc\n", at);
        assertEquals("rfl-history_2026-12-18_170509.txt", file.getFileName().toString());
        assertEquals("RFL1:abc\n", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }
}
