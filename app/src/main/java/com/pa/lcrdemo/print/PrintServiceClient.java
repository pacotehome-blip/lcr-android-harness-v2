package com.pa.lcrdemo.print;

import android.util.Log;

import com.pa.lcr.lcp.log.LogBus;
import com.pa.lcr.lcp.storage.ImprimanteCiterneStore;
import com.pa.lcrdemo.config.LcrConfig;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * PrintServiceClient — envoie une association imprimante↔citerne au service d'impression local
 * (POST http://127.0.0.1:9182/truck-printer, en-tête X-App-Token). 29 oct 2026.
 *
 * Appel réseau local, bloquant : à lancer hors du thread UI. Le service lui-même apparie la
 * imprimante Bluetooth (createBond) si elle n'est pas encore appairée, à partir de la MAC.
 *
 * Résultat : OK, LOCAL_DIRTY (le service a une ligne modifiée à la main pas encore confirmée —
 * demander à l'usager puis renvoyer avec ack=true), ou ERREUR (service absent, jeton refusé, 4xx…).
 */
public final class PrintServiceClient {

    private static final String TAG = "PrintServiceClient";

    private PrintServiceClient() {}

    public static final class Result {
        public final boolean ok;
        public final boolean localDirty;
        public final String  message;
        Result(boolean ok, boolean localDirty, String message) {
            this.ok = ok; this.localDirty = localDirty; this.message = message;
        }
    }

    /**
     * Envoie un formulaire au service (POST /print-form) : meme structure que filgo_print_forms, PDF en base64.
     * Un formulaire inactif retire la copie recue du service (le formulaire embarque de meme code redevient utilise).
     */
    public static Result pushForm(com.pa.lcr.lcp.storage.FormulaireImpressionStore.Row f) {
        try {
            JSONObject body = new JSONObject();
            body.put("code",      f.code);
            body.put("name",      f.name);
            body.put("format",    f.format);
            body.put("version",   f.version);
            body.put("active",    f.active);
            body.put("pdfSha256", f.pdfSha256);
            if (f.manifest != null && !f.manifest.trim().isEmpty()) body.put("manifest", f.manifest);
            if (f.pdf != null && f.pdf.length > 0) {
                body.put("pdfBase64", android.util.Base64.encodeToString(f.pdf, android.util.Base64.NO_WRAP));
            }
            return formCall("POST", LcrConfig.PRINT_FORM_URL, body.toString(), f.code);
        } catch (Exception e) {
            Log.w(TAG, "pushForm ERR: " + e.getMessage());
            LogBus.api(0, "[PRINT-SYNC] formulaire " + f.code + " ERR " + e.getClass().getSimpleName() + " : " + e.getMessage());
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    /**
     * Environnement courant du registre ("dev", "qa", "staging" ou "prod"), tire de l'URL Dataverse chargee
     * (la meme que celle qui choisit le fichier de base de donnees). Le service peut s'en servir pour
     * ranger les bannieres par environnement ; un service qui l'ignore n'est pas affecte.
     */
    static String etiquetteEnvironnement() {
        try {
            String u = LcrConfig.dataverseUrlSansContexte().toLowerCase(java.util.Locale.ROOT);
            if (u.contains("dev-filgo-sonic")) return "dev";
            if (u.contains("qa-filgo-sonic")) return "qa";
            if (u.contains("staging-filgo-sonic")) return "staging";
            return "prod";
        } catch (Exception e) {
            return "dev";
        }
    }

    /** Envoie une banniere au service (POST /print-banner) : code, nom, version, actif, sha256 et logo en base64. */
    public static Result pushBanner(com.pa.lcr.lcp.storage.BanniereImpressionStore.Row b) {
        try {
            JSONObject body = new JSONObject();
            body.put("code",       b.code);
            body.put("name",       b.name);
            body.put("version",    b.version);
            body.put("active",     b.active);
            body.put("logoSha256", b.logoSha256 == null ? "" : b.logoSha256);
            body.put("dataverseId", b.dataverseId == null ? "" : b.dataverseId);
            body.put("env", etiquetteEnvironnement());
            body.put("alias", b.company == null ? "" : b.company);
            if (b.logo != null && b.logo.length > 0) {
                body.put("logoBase64", android.util.Base64.encodeToString(b.logo, android.util.Base64.NO_WRAP));
            }
            return formCall("POST", LcrConfig.PRINT_BANNER_URL, body.toString(), b.code);
        } catch (Exception e) {
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    /**
     * Lit la table des bannieres du service (GET /print-banner) : code -> ligne (version, active, logoSha256, hasLogo).
     * @return null si le service est injoignable ou refuse la requete.
     */
    public static java.util.Map<String, JSONObject> listBanners() {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(LcrConfig.PRINT_BANNER_URL).openConnection();
            try {
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("X-App-Token", LcrConfig.PRINT_SERVICE_TOKEN);
                conn.setRequestProperty("X-Env", etiquetteEnvironnement());
                if (conn.getResponseCode() != 200) return null;
                String resp = readAll(conn.getInputStream());
                org.json.JSONArray a = new JSONObject(resp).optJSONArray("data");
                java.util.Map<String, JSONObject> m = new java.util.HashMap<>();
                if (a != null) for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null) m.put(o.optString("code", ""), o);
                }
                return m;
            } finally { conn.disconnect(); }
        } catch (Exception e) {
            Log.w(TAG, "listBanners ERR: " + e.getMessage());
            return null;
        }
    }

    /** Retire une banniere du service (DELETE /print-banner?code=). */
    public static Result deleteBanner(String code) {
        try {
            return formCall("DELETE", LcrConfig.PRINT_BANNER_URL + "?code="
                    + java.net.URLEncoder.encode(code, "UTF-8"), null, code);
        } catch (Exception e) {
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    /** Retire la copie recue d'un formulaire dans le service (DELETE /print-form?code=). */
    public static Result deleteForm(String code) {
        try {
            return formCall("DELETE", LcrConfig.PRINT_FORM_URL + "?code="
                    + java.net.URLEncoder.encode(code, "UTF-8"), null, code);
        } catch (Exception e) {
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    private static Result formCall(String method, String url, String json, String code) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            try {
                conn.setRequestMethod(method);
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("X-App-Token", LcrConfig.PRINT_SERVICE_TOKEN);
                conn.setRequestProperty("X-Env", etiquetteEnvironnement());
                if (json != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] payload = json.getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream os = conn.getOutputStream()) { os.write(payload); }
                }
                int rc = conn.getResponseCode();
                InputStream is = rc >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String resp = is == null ? "" : readAll(is);
                String err = "", msg = "";
                try {
                    JSONObject j = new JSONObject(resp);
                    err = j.optString("err", "");
                    msg = j.optString("msg", "");
                } catch (Exception ignored) {}
                if (rc == 200) {
                    LogBus.api(0, "[PRINT-SYNC] formulaire " + code + " " + method + " OK");
                    return new Result(true, false, "Envoyé au service d'impression");
                }
                String m = "HTTP " + rc + (err.isEmpty() ? "" : " " + err) + (msg.isEmpty() ? "" : " — " + msg);
                LogBus.api(0, "[PRINT-SYNC] formulaire " + code + " " + method + " ERR : " + m);
                return new Result(false, false, m);
            } finally {
                conn.disconnect();
            }
        } catch (java.net.ConnectException e) {
            LogBus.api(0, "[PRINT-SYNC] service injoignable (formulaire " + code + ") : " + e.getMessage());
            return new Result(false, false, "Service d'impression injoignable (127.0.0.1:9182)");
        } catch (Exception e) {
            LogBus.api(0, "[PRINT-SYNC] formulaire " + code + " ERR " + e.getClass().getSimpleName() + " : " + e.getMessage());
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    public static Result push(ImprimanteCiterneStore.Row r, boolean ack) {
        try {
            JSONObject body = new JSONObject();
            body.put("truckId",     r.truckId);
            body.put("company",     r.company == null ? "" : r.company);
            body.put("driverType",  r.driverType);
            body.put("target",      r.btMac == null ? "" : r.btMac);
            body.put("printerName", r.printerName == null ? "" : r.printerName);
            body.put("format",      r.format);
            if (ack) body.put("ack", true);

            HttpURLConnection conn = (HttpURLConnection) new URL(LcrConfig.PRINT_SERVICE_URL).openConnection();
            try {
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(8000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("X-App-Token", LcrConfig.PRINT_SERVICE_TOKEN);
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) { os.write(payload); }

                int code = conn.getResponseCode();
                InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String resp = is == null ? "" : readAll(is);
                String err = "", msg = "";
                try {
                    JSONObject j = new JSONObject(resp);
                    err = j.optString("err", "");
                    msg = j.optString("msg", "");
                } catch (Exception ignored) {}

                if (code == 200) {
                    LogBus.api(0, "[PRINT-SYNC] service OK truck=" + r.truckId + " format=" + r.format
                        + " driver=" + r.driverType + " cible=" + r.btMac + (ack ? " (ack)" : ""));
                    return new Result(true, false, "Envoyé au service d'impression");
                }
                if (code == 409 && "LOCAL_DIRTY".equals(err)) {
                    LogBus.api(0, "[PRINT-SYNC] service 409 LOCAL_DIRTY truck=" + r.truckId + " format=" + r.format);
                    return new Result(false, true,
                        "Le service d'impression a une version modifiée à la main de cette imprimante");
                }
                String m = "HTTP " + code + (err.isEmpty() ? "" : " " + err) + (msg.isEmpty() ? "" : " — " + msg);
                LogBus.api(0, "[PRINT-SYNC] service ERR truck=" + r.truckId + " : " + m);
                return new Result(false, false, m);
            } finally {
                conn.disconnect();
            }
        } catch (java.net.ConnectException e) {
            Log.w(TAG, "service injoignable: " + e.getMessage());
            LogBus.api(0, "[PRINT-SYNC] service injoignable (installé/démarré ?) : " + e.getMessage());
            return new Result(false, false, "Service d'impression injoignable (127.0.0.1:9182)");
        } catch (Exception e) {
            Log.w(TAG, "push ERR: " + e.getMessage());
            LogBus.api(0, "[PRINT-SYNC] ERR " + e.getClass().getSimpleName() + " : " + e.getMessage());
            return new Result(false, false, "Erreur : " + e.getMessage());
        }
    }

    private static String readAll(InputStream is) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[2048]; int n;
        while ((n = is.read(b)) > 0) bo.write(b, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }
}
