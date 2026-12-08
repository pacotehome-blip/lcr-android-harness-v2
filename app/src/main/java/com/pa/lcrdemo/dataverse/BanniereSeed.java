package com.pa.lcrdemo.dataverse;

import android.content.Context;

import com.pa.lcr.lcp.storage.BanniereImpressionStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Chargement initial de la table locale des bannieres depuis l'export Dataverse du 8 dec 2026
 * (asset bannieres_seed.json : code, nom, actif, identifiant, logo en base64 = miniature exportee).
 * N'ajoute que les codes ABSENTS de la table ; ne remplace jamais une ligne existante. La premiere lecture
 * reussie de Dataverse remplace ensuite ces lignes (version "seed" != version Dataverse) par l'image complete.
 */
final class BanniereSeed {

    /** Valeur de dataverse_modified des lignes venant de l'export. */
    static final String VERSION_SEED = "seed";

    private BanniereSeed() {}

    /** @return nombre de lignes ajoutees. */
    static int charger(Context ctx) throws Exception {
        String json;
        try (InputStream in = ctx.getAssets().open("bannieres_seed.json")) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            json = new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
        JSONArray arr = new JSONArray(json);
        BanniereImpressionStore store = new BanniereImpressionStore(ctx);
        int ajoutees = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String code = BanniereImpressionStore.keyOf(o.optString("code", ""));
            // Le code de reference est filgo_code_e1 : une banniere sans code (GUID) n'est pas chargee.
            if (code.isEmpty() || code.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    || store.get(code) != null) continue;
            BanniereImpressionStore.Row r = new BanniereImpressionStore.Row();
            r.code = code;
            r.name = o.optString("name", "");
            r.active = o.optBoolean("active", true);
            r.dataverseId = o.optString("dataverseId", "");
            r.version = VERSION_SEED;
            r.dataverseModified = VERSION_SEED;
            String b64 = o.optString("logoBase64", "");
            if (!b64.isEmpty()) {
                byte[] logo = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                if (logo.length > 0) {
                    r.logo = logo;
                    byte[] h = MessageDigest.getInstance("SHA-256").digest(logo);
                    StringBuilder sb = new StringBuilder();
                    for (byte x : h) sb.append(String.format("%02x", x));
                    r.logoSha256 = sb.toString();
                }
            }
            if (store.upsertFromDataverse(r)) ajoutees++;
        }
        return ajoutees;
    }
}
