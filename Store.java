package de.foxloader.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Wohin fertige Dateien kommen: normal in die Galerie bzw. den Download-Ordner,
 * auf Wunsch in einen eigenen Ordner (zum Beispiel auf der SD-Karte), dazu Unterordner je Seite.
 */
final class Store {
    static final String FOLDER = "Fox Loader";
    private static final String PART = ".foxpart";
    private static final Object LOCK = new Object();

    private Store() {
    }

    static class Ref {
        String uri = "";
        String path = "";
        String kind = "file";
    }

    // ---------------- Einstellung ----------------

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("foxdm", Context.MODE_PRIVATE);
    }

    static String tree(Context c) {
        return prefs(c).getString("tree", "");
    }

    /** Eigenen Ordner merken (oder mit null wieder den Standard nehmen). */
    static void setTree(Context c, Uri u) {
        // Rechte an frueheren Ordnern bleiben bestehen: die Liste der fertigen Downloads zeigt noch dorthin
        if (u != null) {
            c.getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
        prefs(c).edit().putString("tree", u == null ? "" : u.toString()).apply();
    }

    /** Lesbarer Name des eigenen Ordners, z. B. "SD-Karte › Filme". */
    static String treeName(Context c) {
        String t = tree(c);
        if (t.isEmpty()) {
            return "";
        }
        try {
            String id = DocumentsContract.getTreeDocumentId(Uri.parse(t));
            int i = id.indexOf(':');
            String vol = i > 0 ? id.substring(0, i) : id;
            String p = i > 0 ? id.substring(i + 1) : "";
            String v = "primary".equals(vol) ? "Telefonspeicher" : vol.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}") ? "SD-Karte" : vol;
            return v + (p.isEmpty() ? "" : " \u203A " + p.replace("/", " \u203A "));
        } catch (Exception e) {
            return "eigener Ordner";
        }
    }

    /** Fuer Meldungen: wo liegt die Datei? */
    static String where(Context c, String kind, String sub) {
        String t = treeName(c);
        String s = sub == null || sub.isEmpty() ? "" : "/" + sub;
        return t.isEmpty() ? dirFor(kind) + "/" + FOLDER + s : t + " \u203A " + ownDir(kind) + s;
    }

    // ---------------- Standard-Ordner ----------------

    static String dirFor(String kind) {
        if ("video".equals(kind)) {
            return Environment.DIRECTORY_MOVIES;
        }
        if ("image".equals(kind)) {
            return Environment.DIRECTORY_PICTURES;
        }
        if ("audio".equals(kind)) {
            return Environment.DIRECTORY_MUSIC;
        }
        return Environment.DIRECTORY_DOWNLOADS;
    }

    private static String ownDir(String kind) {
        return "video".equals(kind) ? "Videos" : "image".equals(kind) ? "Bilder" : "audio".equals(kind) ? "Musik" : "Dateien";
    }

    private static Uri collectionFor(String kind) {
        if ("video".equals(kind)) {
            return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        if ("image".equals(kind)) {
            return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        if ("audio".equals(kind)) {
            return MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    // ---------------- Eigener Ordner (SAF) ----------------

    private static Uri child(ContentResolver cr, Uri tree, Uri parent, String name) throws Exception {
        String pid = DocumentsContract.getDocumentId(parent);
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, pid);
        Cursor c = cr.query(kids, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2)) && name.equalsIgnoreCase(c.getString(1))) {
                        return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                    }
                }
            } finally {
                c.close();
            }
        }
        Uri d = DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (d == null) {
            throw new Exception("Ordner \u201E" + name + "\u201C l\u00E4sst sich nicht anlegen");
        }
        return d;
    }

    private static Uri treeDir(Context c, String kind, String sub) throws Exception {
        ContentResolver cr = c.getContentResolver();
        Uri tree = Uri.parse(tree(c));
        try {
            Uri d = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            List<String> path = new ArrayList<>();
            path.add(ownDir(kind));
            for (String s : sub.split("/")) {
                if (!s.trim().isEmpty()) {
                    path.add(s.trim());
                }
            }
            synchronized (LOCK) {
                for (String s : path) {
                    d = child(cr, tree, d, s);
                }
            }
            return d;
        } catch (SecurityException | IllegalArgumentException e) {
            throw new Exception("Dein eigener Ordner ist nicht erreichbar (SD-Karte entfernt?). W\u00E4hle ihn in den Einstellungen neu.");
        }
    }

    static boolean isDoc(String uri) {
        return uri != null && uri.startsWith("content://") && uri.contains("/document/");
    }

    // ---------------- Datei anlegen, fertigstellen, loeschen ----------------

    /** Der Dateityp muss zur Endung passen, sonst macht Android aus "buch.epub" ein "buch.epub.zip". */
    private static String mimeFor(String kind, String ext, String mime) {
        if (ext == null || ext.isEmpty()) {
            return mime;
        }
        String e = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
        if ("file".equals(kind)) {
            return e == null ? "application/octet-stream" : e;
        }
        return e != null && e.startsWith(kind + "/") ? e : mime;
    }

    /** Neue, noch unfertige Datei anlegen. */
    static Ref create(Context c, String kind, String sub, String name, String ext, String mime) throws Exception {
        Ref r = new Ref();
        r.kind = kind;
        String s = sub == null ? "" : sub;
        String base = name == null || name.isEmpty() ? "download" : name;
        String file = ext == null || ext.isEmpty() ? base : base + "." + ext;
        String mt = mimeFor(kind, ext, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
        ContentResolver cr = c.getContentResolver();
        if (!tree(c).isEmpty()) {
            Uri dir = treeDir(c, kind, s);
            Uri u = DocumentsContract.createDocument(cr, dir, "application/octet-stream", file + PART);
            if (u == null) {
                throw new Exception("In deinen Ordner l\u00E4sst sich nicht schreiben");
            }
            r.uri = u.toString();
            return r;
        }
        String rel = dirFor(kind) + "/" + FOLDER + (s.isEmpty() ? "" : "/" + s);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, file);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mt);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = null;
            try {
                u = cr.insert(collectionFor(kind), v);
            } catch (Exception e) {
                u = null;
            }
            if (u == null && !"file".equals(kind)) {
                // passt nicht in Galerie/Musik: in den Download-Ordner
                r.kind = "file";
                v.put(MediaStore.MediaColumns.MIME_TYPE, mimeFor("file", ext, mt));
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + (s.isEmpty() ? "" : "/" + s));
                u = cr.insert(collectionFor("file"), v);
            }
            if (u == null) {
                throw new Exception("Speicher nimmt die Datei nicht an");
            }
            r.uri = u.toString();
            return r;
        }
        File dir = new File(Environment.getExternalStorageDirectory(), rel);
        dir.mkdirs();
        File f = new File(dir, file);
        int k = 1;
        while (f.exists()) {
            f = new File(dir, base + " (" + (k++) + ")" + (ext == null || ext.isEmpty() ? "" : "." + ext));
        }
        new FileOutputStream(f).close();
        r.path = f.getAbsolutePath();
        return r;
    }

    /** Offene Datei zum Schreiben; null, wenn es sie nicht mehr gibt. */
    static ParcelFileDescriptor open(Context c, Ref r, String mode) {
        try {
            if (!r.uri.isEmpty() && r.path.isEmpty()) {
                return c.getContentResolver().openFileDescriptor(Uri.parse(r.uri), mode);
            }
            File f = new File(r.path);
            if (!f.exists()) {
                return null;
            }
            return ParcelFileDescriptor.open(f, "w".equals(mode) ? ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE : ParcelFileDescriptor.MODE_READ_WRITE);
        } catch (Exception e) {
            return null;
        }
    }

    /** Datei ist komplett: sichtbar machen und in der Galerie anmelden. */
    static void finish(Context c, Ref r, String mime) {
        ContentResolver cr = c.getContentResolver();
        if (!r.path.isEmpty()) {
            MediaScannerConnection.scanFile(c, new String[]{r.path}, new String[]{mime}, null);
            try {
                r.uri = FileProvider.getUriForFile(c, c.getPackageName() + ".foxupdate", new File(r.path)).toString();
            } catch (Exception e) {
                r.uri = Uri.fromFile(new File(r.path)).toString();
            }
            return;
        }
        Uri u = Uri.parse(r.uri);
        if (isDoc(r.uri)) {
            String n = docName(cr, u);
            if (!n.contains(PART)) {
                return;
            }
            String want = n.substring(0, n.indexOf(PART));
            try {
                Uri x = DocumentsContract.renameDocument(cr, u, want);
                if (x != null) {
                    r.uri = x.toString();
                }
            } catch (Exception e) {
                copyDoc(c, r, u, want, mime);
            }
            return;
        }
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(u, v, null, null);
        } catch (Exception ignored) {
            // egal
        }
    }

    private static String docName(ContentResolver cr, Uri u) {
        try {
            Cursor c = cr.query(u, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        String s = c.getString(0);
                        return s == null ? "" : s;
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Exception ignored) {
            // egal
        }
        return "";
    }

    // Manche Speicher koennen nicht umbenennen: unter dem richtigen Namen neu anlegen
    private static void copyDoc(Context c, Ref r, Uri from, String name, String mime) {
        ContentResolver cr = c.getContentResolver();
        try {
            String id = DocumentsContract.getDocumentId(from);
            int sl = id.lastIndexOf('/');
            if (sl < 0) {
                return;
            }
            Uri dir = DocumentsContract.buildDocumentUriUsingTree(from, id.substring(0, sl));
            Uri to = DocumentsContract.createDocument(cr, dir, mime == null || mime.isEmpty() ? "application/octet-stream" : mime, name);
            if (to == null) {
                return;
            }
            InputStream in = cr.openInputStream(from);
            OutputStream out = cr.openOutputStream(to);
            byte[] b = new byte[262144];
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
            }
            in.close();
            out.close();
            r.uri = to.toString();
            DocumentsContract.deleteDocument(cr, from);
        } catch (Exception ignored) {
            // Datei bleibt unter dem vorlaeufigen Namen liegen
        }
    }

    /** Aeltere Handys: hinter der eigenen Dateifreigabe steckt eine normale Datei im Speicher. */
    static File own(Context c, String uri) {
        try {
            Uri u = Uri.parse(uri);
            List<String> p = u.getPathSegments();
            if (!(c.getPackageName() + ".foxupdate").equals(u.getAuthority()) || p.size() < 2 || !"ext".equals(p.get(0))) {
                return null;
            }
            File root = Environment.getExternalStorageDirectory().getCanonicalFile();
            File f = root;
            for (int i = 1; i < p.size(); i++) {
                f = new File(f, p.get(i));
            }
            f = f.getCanonicalFile();
            return f.getPath().startsWith(root.getPath() + "/") ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    static void delete(Context c, String uri, String path) throws Exception {
        if (path != null && !path.isEmpty() && new File(path).isFile()) {
            new File(path).delete();
            return;
        }
        if (uri == null || !uri.startsWith("content://")) {
            return;
        }
        File own = own(c, uri);
        if (own != null) {
            if (own.exists() && !own.delete()) {
                throw new Exception("Die Datei l\u00E4sst sich nicht l\u00F6schen");
            }
            MediaScannerConnection.scanFile(c, new String[]{own.getPath()}, null, null); // auch aus der Galerie nehmen
            return;
        }
        Uri u = Uri.parse(uri);
        if (isDoc(uri)) {
            DocumentsContract.deleteDocument(c.getContentResolver(), u);
        } else {
            c.getContentResolver().delete(u, null, null);
        }
    }

    static long copy(File src, OutputStream out) throws Exception {
        FileInputStream in = new FileInputStream(src);
        byte[] b = new byte[262144];
        long s = 0;
        int n;
        while ((n = in.read(b)) > 0) {
            out.write(b, 0, n);
            s += n;
        }
        in.close();
        return s;
    }
}
