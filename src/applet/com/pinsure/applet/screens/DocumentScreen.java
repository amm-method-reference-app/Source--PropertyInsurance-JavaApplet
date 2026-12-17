package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.io.File;
import java.io.IOException;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.FileDialogs;
import com.pinsure.applet.Form;
import com.pinsure.applet.FormDialog;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;
import com.pinsure.common.Base64Codec;

/**
 * doc/list, doc/upload (file chooser, base64), doc/get (saved with a chooser), corr/templates, corr/preview,
 * corr/generate, corr/list. Documents and letters belong to a customer, policy or claim: the user names the record by
 * type and id.
 */
public final class DocumentScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final Form docEntity = new Form(3);
    private final ListPanel documents;
    private final JButton upload;
    private final JButton download;
    private final Form corrEntity = new Form(3);
    private final ListPanel letters;
    private final ListPanel templates;
    private final JButton preview;
    private final JButton generate;

    public DocumentScreen(PinsureApplet app) {
        super(app);
        // ---- documents
        docEntity.combo("entityType", "Record type", true, "CUSTOMER", "POLICY", "CLAIM");
        docEntity.integer("entityId", "Record id", true, 1, Integer.MAX_VALUE);
        documents = new ListPanel(app, "doc", "list", docEntity, null,
                new String[] {"Id", "Type", "File name", "Content type", "Size", "Description", "Uploaded by",
                    "Uploaded"},
                new String[] {"documentId", "docType", "fileName", "contentType", "sizeBytes", "description",
                    "uploadedBy", "uploadedAt"},
                "No documents are stored for this record.");
        upload = button("Upload...", 'U', new Runnable() {
            public void run() {
                upload();
            }
        });
        download = button("Download...", 'D', new Runnable() {
            public void run() {
                download();
            }
        });
        documents.addButton(upload);
        documents.addButton(download);

        // ---- correspondence
        corrEntity.combo("entityType", "Record type", true, "CUSTOMER", "POLICY", "CLAIM");
        corrEntity.integer("entityId", "Record id", true, 1, Integer.MAX_VALUE);
        letters = new ListPanel(app, "corr", "list", corrEntity, null,
                new String[] {"Id", "Template", "Recipient", "Subject", "Status", "Created", "Created by"},
                new String[] {"corrId", "templateCode", "recipientName", "subjectText", "statusCode", "createdAt",
                    "createdBy"},
                "No letters were generated for this record.");
        templates = new ListPanel(app, "corr", "templates", null, null,
                new String[] {"Code", "Name", "Subject"},
                new String[] {"templateCode", "templateName", "subjectText"}, "No letter templates.");
        preview = button("Preview", 'P', new Runnable() {
            public void run() {
                letter(false);
            }
        });
        generate = button("Generate", 'G', new Runnable() {
            public void run() {
                letter(true);
            }
        });
        templates.addButton(preview);
        templates.addButton(generate);
        JSplitPane corr = new JSplitPane(JSplitPane.VERTICAL_SPLIT, templates, letters);
        corr.setResizeWeight(0.4);

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Documents", documents);
        tabs.addTab("Letters", corr);
        add(tabs, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Documents";
    }

    @Override
    public String permission() {
        return "DOC_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
        templates.search();
    }

    private void setEditing() {
        boolean edit = session().hasPermission("DOC_EDIT");
        upload.setEnabled(edit);
        generate.setEnabled(edit);
    }

    // ------------------------------------------------------------------ documents
    private void upload() {
        final Map<String, Object> entity = docEntity.collect();
        if (entity == null) {
            setStatus("Enter the record type and id above first.");
            return;
        }
        File file = FileDialogs.chooseOpen(this);
        if (file == null) {
            return;
        }
        byte[] bytes;
        try {
            bytes = FileDialogs.readForUpload(file);
        } catch (IOException ex) {
            Ui.error(this, ex.getMessage() == null ? "The file could not be read." : ex.getMessage());
            return;
        }
        if (bytes.length == 0) {
            Ui.error(this, "The file is empty.");
            return;
        }
        String fileName = FileDialogs.baseName(file);
        Form f = new Form();
        f.component("File", new javax.swing.JLabel(fileName + " (" + bytes.length + " bytes)"));
        lookups().category(f.combo("docType", "Document type", true, new JComboBox()), "DOC_TYPE", false);
        f.area("description", "Description", false);
        Map<String, Object> fixed = args("entityType", entity.get("entityType"), "entityId", entity.get("entityId"),
                "fileName", fileName, "contentType", FileDialogs.contentTypeFor(fileName), "contentBase64",
                Base64Codec.encode(bytes));
        FormDialog.open(app, this, "Upload document", f, "doc", "upload", fixed, "Upload", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("Document uploaded.");
                FormDialog.showText(DocumentScreen.this, "Document uploaded", Detail.render(data));
                documents.search();
            }
        });
    }

    private void download() {
        Map<String, Object> row = documents.selected();
        if (row == null) {
            setStatus("Select a document first.");
            return;
        }
        final String fallbackName = Ui.text(row.get("fileName"));
        setStatus("Downloading...");
        call("doc", "get", args("documentId", row.get("documentId")), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                Object content = data.get("contentBase64");
                if (!(content instanceof String)) {
                    Ui.error(DocumentScreen.this, "The server sent no file content.");
                    return;
                }
                byte[] bytes;
                try {
                    bytes = Base64Codec.decode((String) content);
                } catch (IllegalArgumentException ex) {
                    Ui.error(DocumentScreen.this, "The file content from the server could not be decoded.");
                    return;
                }
                String name = Ui.text(Ui.map(data, "document").get("fileName"));
                File target = FileDialogs.chooseSave(DocumentScreen.this, name.length() == 0 ? fallbackName : name);
                if (target == null) {
                    setStatus("Download cancelled; nothing was saved.");
                    return;
                }
                try {
                    FileDialogs.write(target, bytes);
                    setStatus("Saved " + bytes.length + " bytes to " + target.getName() + ".");
                } catch (IOException ex) {
                    Ui.error(DocumentScreen.this, "The file could not be saved.");
                }
            }
        }, download);
    }

    // ------------------------------------------------------------------ correspondence
    private void letter(final boolean generateIt) {
        Map<String, Object> template = templates.selected();
        if (template == null) {
            setStatus("Select a template first.");
            return;
        }
        Map<String, Object> entity = corrEntity.collect();
        if (entity == null) {
            setStatus("Enter the record type and id above the letter list first.");
            return;
        }
        Map<String, Object> body = args("templateCode", template.get("templateCode"), "entityType",
                entity.get("entityType"), "entityId", entity.get("entityId"));
        if (generateIt) {
            if (!Ui.confirm(this, "Generate and store this letter for the record?")) {
                return;
            }
            act("Letter generated", "corr", "generate", body, new Runnable() {
                public void run() {
                    letters.search();
                }
            }, generate);
        } else {
            act("Letter preview", "corr", "preview", body, null, preview);
        }
    }
}
