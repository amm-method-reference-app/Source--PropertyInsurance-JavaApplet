package com.pinsure.applet;

import java.awt.Component;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import javax.swing.JFileChooser;

/**
 * File choosers for uploads and saves. The applet only reads the file the user picked and writes the file the user
 * named; it never touches other paths. Uploads are limited to what one request can carry (1 MB, base64 adds a third).
 */
public final class FileDialogs {
    /** Largest raw file that fits one JSON request after base64 encoding (see ApiProtocol.MAX_BODY_BYTES). */
    public static final int MAX_UPLOAD_BYTES = 700 * 1024;

    private FileDialogs() {
    }

    /** Asks the user for a file to read; null when cancelled. */
    public static File chooseOpen(Component parent) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Choose a file to upload");
        if (fc.showOpenDialog(parent) != JFileChooser.APPROVE_OPTION) {
            return null;
        }
        return fc.getSelectedFile();
    }

    /** Asks the user where to save; null when cancelled. */
    public static File chooseSave(Component parent, String suggestedName) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("Save as");
        if (suggestedName != null && suggestedName.length() > 0) {
            fc.setSelectedFile(new File(suggestedName));
        }
        if (fc.showSaveDialog(parent) != JFileChooser.APPROVE_OPTION) {
            return null;
        }
        return fc.getSelectedFile();
    }

    /** Reads a whole file, refusing anything larger than {@link #MAX_UPLOAD_BYTES}. */
    public static byte[] readForUpload(File f) throws IOException {
        if (f.length() > MAX_UPLOAD_BYTES) {
            throw new IOException("The file is larger than 700 KB and cannot be sent in one request.");
        }
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        } finally {
            in.close();
        }
    }

    /** Writes bytes to the file the user chose. */
    public static void write(File f, byte[] data) throws IOException {
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    /** The name part of a path, without any folder, for display and for the upload file name. */
    public static String baseName(File f) {
        return f.getName();
    }

    /**
     * Content type sent with an upload, taken from the file extension. Unknown extensions give
     * application/octet-stream; the server decides which extensions it accepts.
     */
    public static String contentTypeFor(String fileName) {
        String n = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ENGLISH);
        int dot = n.lastIndexOf('.');
        String ext = dot < 0 ? "" : n.substring(dot + 1);
        if (ext.equals("pdf")) {
            return "application/pdf";
        }
        if (ext.equals("png")) {
            return "image/png";
        }
        if (ext.equals("jpg") || ext.equals("jpeg")) {
            return "image/jpeg";
        }
        if (ext.equals("gif")) {
            return "image/gif";
        }
        if (ext.equals("txt")) {
            return "text/plain";
        }
        if (ext.equals("csv")) {
            return "text/csv";
        }
        if (ext.equals("doc")) {
            return "application/msword";
        }
        if (ext.equals("docx")) {
            return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        }
        if (ext.equals("xls")) {
            return "application/vnd.ms-excel";
        }
        if (ext.equals("xlsx")) {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }
        return "application/octet-stream";
    }
}
