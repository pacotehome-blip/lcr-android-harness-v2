package com.pa.lcr.lcp.storage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Copie locale des en-tetes par unite organisationnelle (table entete_unite de lcr_delivery.db), lue dans
 * Dataverse msdyn_organizationalunit : adresse, telephones (gs_headerline1/2), pied de page (gs_footerline1/2).
 * 8 dec 2026.
 */
public class EnteteUniteStore {

    private static final String TABLE = "entete_unite";

    private final DeliveryDb helper;

    public EnteteUniteStore(Context ctx) {
        this.helper = new DeliveryDb(ctx);
    }

    public static final class Row {
        public String  code = "";
        public String  name = "";
        public String  addressLine1 = "";
        public String  city = "";
        public String  province = "";
        public String  postalCode = "";
        public String  phone = "";
        public String  tollFreePhone = "";
        public String  footerLine1 = "";
        public String  footerLine2 = "";
        public String  codePa = "";
        public String  referenceErp = "";
        public String  mapKey = "";
        public boolean active = true;
        public String  dataverseId = "";
        public String  dataverseModified = "";

        static Row from(Cursor c) {
            Row r = new Row();
            r.code = s(c, "code");
            r.name = s(c, "name");
            r.addressLine1 = s(c, "address_line1");
            r.city = s(c, "city");
            r.province = s(c, "province");
            r.postalCode = s(c, "postal_code");
            r.phone = s(c, "phone");
            r.tollFreePhone = s(c, "tollfree_phone");
            r.footerLine1 = s(c, "footer_line1");
            r.footerLine2 = s(c, "footer_line2");
            r.codePa = s(c, "code_pa");
            r.referenceErp = s(c, "reference_erp");
            r.mapKey = s(c, "map_key");
            r.active = c.getInt(c.getColumnIndexOrThrow("active")) != 0;
            r.dataverseId = s(c, "dataverse_id");
            r.dataverseModified = s(c, "dataverse_modified");
            return r;
        }

        private static String s(Cursor c, String col) {
            int i = c.getColumnIndexOrThrow(col);
            return c.isNull(i) ? "" : c.getString(i);
        }
    }

    public static String keyOf(String code) {
        return code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
    }

    public Row get(String code) {
        SQLiteDatabase db = helper.getReadableDatabase();
        try (Cursor c = db.query(TABLE, null, "code=?", new String[]{ keyOf(code) }, null, null, null, "1")) {
            return c.moveToFirst() ? Row.from(c) : null;
        }
    }

    public List<Row> listAll() {
        List<Row> out = new ArrayList<>();
        SQLiteDatabase db = helper.getReadableDatabase();
        try (Cursor c = db.query(TABLE, null, null, null, null, null, "code ASC")) {
            while (c.moveToNext()) out.add(Row.from(c));
        }
        return out;
    }

    /** @return true si la ligne a change. */
    public boolean upsertFromDataverse(Row r) {
        r.code = keyOf(r.code);
        Row old = get(r.code);
        if (old != null && old.dataverseModified.equals(r.dataverseModified) && old.active == r.active) return false;
        ContentValues cv = new ContentValues();
        cv.put("code", r.code);
        cv.put("name", r.name);
        cv.put("address_line1", r.addressLine1);
        cv.put("city", r.city);
        cv.put("province", r.province);
        cv.put("postal_code", r.postalCode);
        cv.put("phone", r.phone);
        cv.put("tollfree_phone", r.tollFreePhone);
        cv.put("footer_line1", r.footerLine1);
        cv.put("footer_line2", r.footerLine2);
        cv.put("code_pa", r.codePa);
        cv.put("reference_erp", r.referenceErp);
        cv.put("map_key", r.mapKey);
        cv.put("active", r.active ? 1 : 0);
        cv.put("dataverse_id", r.dataverseId);
        cv.put("dataverse_modified", r.dataverseModified);
        cv.put("ts_updated_ms", System.currentTimeMillis());
        helper.getWritableDatabase().insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        return true;
    }

    public void delete(String code) {
        helper.getWritableDatabase().delete(TABLE, "code=?", new String[]{ keyOf(code) });
    }
}
