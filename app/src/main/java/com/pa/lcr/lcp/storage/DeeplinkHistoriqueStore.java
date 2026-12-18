package com.pa.lcr.lcp.storage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;

/**
 * FILGO-REGISTRE -- historique des deeplinks recus (table deeplink_historique de la BD de l'environnement courant),
 * 30 jours au maximum : les lignes plus vieilles sont supprimees a chaque ajout et a chaque lecture.
 * Fait partie de la BD, donc de la sauvegarde de la base.
 */
public final class DeeplinkHistoriqueStore {

    public static final long JOURS_MAX = 30L;
    private static final long DUREE_MAX_MS = JOURS_MAX * 24L * 60L * 60L * 1000L;
    private static final String TABLE = "deeplink_historique";

    private DeeplinkHistoriqueStore() {}

    public static final class Row {
        public long id;
        public long recuMs;
        public String host = "";
        public String woNum = "";
        public String serialId = "";
        public String btMac = "";
        public String orgUrl = "";
        public String env = "";
        public String uri = "";
    }

    /** Appelee par DeliveryDb (onCreate et migration v37). */
    public static void creerTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " (" +
                "id        INTEGER PRIMARY KEY AUTOINCREMENT," +
                "recu_ms   INTEGER NOT NULL," +
                "host      TEXT," +
                "wo_num    TEXT," +
                "serial_id TEXT," +
                "bt_mac    TEXT," +
                "org_url   TEXT," +
                "env       TEXT," +
                "uri       TEXT)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_deeplink_historique_recu ON " + TABLE + " (recu_ms)");
    }

    private static String nz(String s) { return s == null ? "" : s; }

    /** Ajoute un deeplink recu. Ne leve jamais d'exception : l'historique ne doit pas gener la livraison. */
    public static void enregistrer(Context ctx, String uri, String host, String woNum, String serialId,
                                   String btMac, String orgUrl) {
        try {
            DeliveryDb helper = new DeliveryDb(ctx);
            SQLiteDatabase db = helper.getWritableDatabase();
            creerTable(db); // BD deja ouverte avant la migration : sans effet si la table existe
            ContentValues cv = new ContentValues();
            cv.put("recu_ms", System.currentTimeMillis());
            cv.put("host", nz(host));
            cv.put("wo_num", nz(woNum));
            cv.put("serial_id", nz(serialId));
            cv.put("bt_mac", nz(btMac));
            cv.put("org_url", nz(orgUrl));
            cv.put("env", NomBd.etiquette(ctx));
            cv.put("uri", nz(uri));
            db.insert(TABLE, null, cv);
            purger(db);
        } catch (Throwable t) {
            android.util.Log.w("DeeplinkHistorique", "enregistrer : " + t.getMessage());
        }
    }

    private static int purger(SQLiteDatabase db) {
        return db.delete(TABLE, "recu_ms < ?", new String[]{String.valueOf(System.currentTimeMillis() - DUREE_MAX_MS)});
    }

    /** Les deeplinks des 30 derniers jours, le plus recent d'abord. */
    public static List<Row> liste(Context ctx) {
        List<Row> out = new ArrayList<>();
        try {
            SQLiteDatabase db = new DeliveryDb(ctx).getWritableDatabase();
            creerTable(db);
            purger(db);
            try (Cursor c = db.query(TABLE, null, null, null, null, null, "recu_ms DESC")) {
                while (c.moveToNext()) {
                    Row r = new Row();
                    r.id = c.getLong(c.getColumnIndexOrThrow("id"));
                    r.recuMs = c.getLong(c.getColumnIndexOrThrow("recu_ms"));
                    r.host = s(c, "host");
                    r.woNum = s(c, "wo_num");
                    r.serialId = s(c, "serial_id");
                    r.btMac = s(c, "bt_mac");
                    r.orgUrl = s(c, "org_url");
                    r.env = s(c, "env");
                    r.uri = s(c, "uri");
                    out.add(r);
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("DeeplinkHistorique", "liste : " + t.getMessage());
        }
        return out;
    }

    private static String s(Cursor c, String col) {
        String v = c.getString(c.getColumnIndexOrThrow(col));
        return v == null ? "" : v;
    }
}
