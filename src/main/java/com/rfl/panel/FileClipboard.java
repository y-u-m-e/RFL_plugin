package com.rfl.panel;

import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.File;
import java.util.Collections;
import java.util.List;

import lombok.extern.slf4j.Slf4j;

/**
 * Puts one file on the system clipboard as a file list, the way a file manager's Copy does, so
 * pasting into Discord attaches it. Used when the encrypted plugin history is too long for one
 * Discord message.
 */
@Slf4j
final class FileClipboard
{
    private FileClipboard()
    {
    }

    /**
     * Swing EDT: puts {@code file} on the system clipboard.
     *
     * @return false when another program holds the clipboard right now; try again later
     */
    static boolean copy(File file)
    {
        try
        {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new FileSelection(file), null);
            return true;
        }
        catch (IllegalStateException e)
        {
            log.warn("Clipboard unavailable", e);
            return false;
        }
    }

    /** A one-file list, offered only as {@link DataFlavor#javaFileListFlavor}. */
    static final class FileSelection implements Transferable
    {
        private final List<File> files;

        FileSelection(File file)
        {
            files = Collections.singletonList(file);
        }

        @Override
        public DataFlavor[] getTransferDataFlavors()
        {
            return new DataFlavor[] { DataFlavor.javaFileListFlavor };
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor)
        {
            return DataFlavor.javaFileListFlavor.equals(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException
        {
            if (!isDataFlavorSupported(flavor))
            {
                throw new UnsupportedFlavorException(flavor);
            }
            return files;
        }
    }
}
