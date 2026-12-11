package com.pa.lcr.lcp.storage;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Backup local durable, un fichier JSON par livraison, écrit dans le dossier public
 * Téléchargements — SURVIT à une désinstallation de l'app (contrairement à la BD SQLite
 * privée). Demande Paul, 31 juillet 2026, suite à la perte du ticket 10898 (livraison
 * jamais synchronisée avant désinstallation, donc perdue avec la BD locale).
 *
 * Best-effort total : un backup manqué ne doit JAMAIS faire échouer la livraison elle-même
 * ni le push Dataverse. Toujours appelé depuis un thread d'arrière-plan.
 *
 * Utilise le même pattern dual Android Q+/legacy déjà en place dans MainActivity pour
 * l'export de BD (MediaStore pour Q+, écriture directe pour Android 9-10).
 */
public class LocalDeliveryBackup {

    private static final String TAG = "LocalDeliveryBackup";

    /**
     * Écrit une copie JSON de la livraison dans Téléchargements. Nom de fichier unique par
     * wo+ticket pour éviter tout écrasement accidentel.
     *
     * @param ctx        contexte applicatif (getApplicationContext() suffit)
     * @param woNum      #wo de la livraison
     * @param ticketNo   ticket_no de la livraison
     * @param payload    JSON déjà construit (mêmes champs que ceux poussés vers Dataverse)
     */
    public static void backupDeliveryAsync(Context ctx, String woNum, String ticketNo, JSONObject payload) {
        new Thread(() -> backupDelivery(ctx, woNum, ticketNo, payload), "LocalDeliveryBackup").start();
    }

    // ✅ AJOUTÉ (17 sept 2026, demande Paul — "si j'ai le fichier
    // ..._234.json, c'est que la livraison est complétée, je n'ai plus
    // besoin de ..._2181af90-....json") — trouvé : à l'armement,
    // backupDeliveryAsync() est appelé avec jobId comme "ticketNo" (le
    // vrai ticket n'est pas encore connu) — le fichier s'appelle donc
    // filgo_livraison_<wo>_<jobId>.json. À la fin de la livraison, un
    // DEUXIÈME fichier est écrit sous filgo_livraison_<wo>_<ticket>.json
    // (nom différent, donc backupViaMediaStore ne le détecte jamais
    // comme "le même fichier" — les deux coexistent indéfiniment). Le
    // premier fichier (nommé par jobId) devient redondant dès que le
    // second (nommé par le vrai ticket) existe — supprimé explicitement
    // juste après l'écriture du fichier final, par son nom exact
    // reconstruit à partir du même jobId.
    public static void deleteArmementBackupAsync(Context ctx, String woNum, String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        new Thread(() -> deleteArmementBackup(ctx, woNum, jobId), "LocalDeliveryBackupCleanupArmement").start();
    }

    private static void deleteArmementBackup(Context ctx, String woNum, String jobId) {
        try {
            String safeWo = (woNum != null ? woNum : "wo").replaceAll("[^A-Za-z0-9_-]", "_");
            String safeJobId = jobId.replaceAll("[^A-Za-z0-9_-]", "_");
            // Nom avec étiquette d'environnement (11 déc. 2026) ; l'ancien nom (sans étiquette) n'est supprimé que
            // pour DEV, jamais pour un autre environnement.
            String envTag = etiquetteEnv(ctx);
            java.util.List<String> noms = new java.util.ArrayList<>();
            noms.add("filgo_livraison_" + envTag + "_" + safeWo + "_" + safeJobId + ".json");
            if ("dev".equals(envTag)) noms.add("filgo_livraison_" + safeWo + "_" + safeJobId + ".json");

            for (String fileName : noms) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                String[] projection = { MediaStore.MediaColumns._ID };
                String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
                String[] selectionArgs = { fileName };
                try (android.database.Cursor c = ctx.getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection,
                        selection, selectionArgs, null)) {
                    if (c != null && c.moveToFirst()) {
                        long id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
                        Uri uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                        int n = ctx.getContentResolver().delete(uri, null, null);
                        Log.i(TAG, "deleteArmementBackup: " + fileName + " supprimé=" + (n > 0));
                    } else {
                        Log.i(TAG, "deleteArmementBackup: " + fileName + " introuvable (déjà supprimé ou jamais écrit)");
                    }
                }
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File f = new File(dir, fileName);
                boolean ok = f.exists() && f.delete();
                Log.i(TAG, "deleteArmementBackup (legacy): " + fileName + " supprimé=" + ok);
            }
            }
        } catch (Exception e) {
            // Best-effort seulement — jamais bloquant pour la livraison elle-même.
            Log.w(TAG, "deleteArmementBackup ERR (non-bloquant, jobId=" + jobId + "): " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.deleteArmementBackup", e); } catch (Exception ignored) {}
        }
    }

    // =========================================================
    // ✅ AJOUTÉ (11 déc. 2026, demande Paul — « il faut ajouter une étiquette prod au json et dans les fichiers aussi
    // pour s'assurer qu'ils ne montent pas en prod si je suis en dev ») — les JSON de Téléchargements ne sont pas
    // propres à un environnement : une base PROD vide « restaurait » les livraisons faites en DEV et les envoyait en PROD
    // (constaté le 11 déc. : 2 livraisons de novembre dans filgo_lcr_delivery_statuses de PROD).
    // Désormais : champ "env" dans le JSON, étiquette dans le nom du fichier, et TOUTE lecture (restauration, nettoyage,
    // purge, reprise d'une livraison en cours) ignore les fichiers d'un autre environnement — sans jamais les modifier
    // ni les supprimer. Un fichier sans champ "env" (écrit avant ce changement) est considéré comme DEV.
    // =========================================================

    /** Étiquette de l'environnement actif : "dev", "qa", "staging", "prod". */
    private static String etiquetteEnv(Context ctx) {
        try { return NomBd.etiquette(ctx); } catch (Exception e) { return "dev"; }
    }

    /** Environnement inscrit dans un JSON de backup ("dev" si absent : fichiers antérieurs à l'étiquette). */
    static String envDuJson(JSONObject j) {
        String e = j == null ? "" : j.optString("env", "").trim().toLowerCase(java.util.Locale.ROOT);
        return e.isEmpty() ? "dev" : e;
    }

    /** true si ce JSON appartient à l'environnement actif. */
    static boolean memeEnvironnement(Context ctx, JSONObject j) {
        return envDuJson(j).equals(etiquetteEnv(ctx));
    }

    /** Idem, à partir du contenu brut du fichier (illisible : on ne le garde pas — jamais restauré par erreur). */
    static boolean memeEnvironnement(Context ctx, byte[] raw) {
        try {
            return memeEnvironnement(ctx, new JSONObject(new String(raw, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return false;
        }
    }

    private static void backupDelivery(Context ctx, String woNum, String ticketNo, JSONObject payload) {
        try {
            String safeWo = (woNum != null ? woNum : "wo").replaceAll("[^A-Za-z0-9_-]", "_");
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "le nom du fichier
            // n'est pas concluant") — trouvé : ne traitait que le cas
            // null comme "pas de ticket" — une chaîne VIDE ("") passait
            // ce test et gardait le nom littéral, causant une collision
            // (même nom de fichier pour deux événements différents).
            // Traite maintenant vide ET null de la même façon.
            String safeTicket = (ticketNo != null && !ticketNo.trim().isEmpty() ? ticketNo : String.valueOf(System.currentTimeMillis()))
                    .replaceAll("[^A-Za-z0-9_-]", "_");
            String envTag = etiquetteEnv(ctx);
            String fileName = "filgo_livraison_" + envTag + "_" + safeWo + "_" + safeTicket + ".json";
            // Copie : le JSON passé par l'appelant n'est pas modifié.
            JSONObject avecEnv = new JSONObject(payload.toString());
            avecEnv.put("env", envTag.toUpperCase(java.util.Locale.ROOT));
            byte[] bytes = avecEnv.toString(2).getBytes(StandardCharsets.UTF_8);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                backupViaMediaStore(ctx, fileName, bytes);
            } else {
                backupViaLegacyFile(ctx, fileName, bytes);
            }
        } catch (Exception e) {
            // Best-effort seulement — jamais bloquant pour la livraison elle-même.
            Log.w(TAG, "backupDelivery ERR (ticket=" + ticketNo + "): " + e.getMessage());
            try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.backupDelivery", e); } catch (Exception ignored) {}
        }
    }

    // ✅ FIX (7 août 2026, demande Paul) — visibilité élargie (package-private,
    // au lieu de private) pour être réutilisée par DeliveryLogStore.backupAndClearAllAsync().
    static void backupViaMediaStore(Context ctx, String fileName, byte[] bytes) {
        try {
            // ✅ CORRIGÉ (28 août 2026, demande Paul — "j'ai des duplicatats
            // pourquoi???") — trouvé : MediaStore.insert() ne remplace
            // JAMAIS un fichier existant portant le même DISPLAY_NAME —
            // il crée systématiquement une NOUVELLE entrée avec un
            // suffixe "(1)", "(2)", etc. pour éviter toute collision de
            // nom. Chaque tentative de "mise à jour" d'un backup déjà
            // écrit (filet de sécurité qui se met à jour, ou deux
            // chemins de fin de livraison écrivant sur le même nom)
            // créait donc un fichier séparé au lieu de vraiment le
            // remplacer. Cherche maintenant d'abord si une entrée avec ce
            // nom exact existe déjà — si oui, écrit PAR-DESSUS (troncature)
            // via son URI existant, jamais une nouvelle insertion.
            Uri outUri = null;
            String[] projection = { MediaStore.MediaColumns._ID };
            String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
            String[] selectionArgs = { fileName };
            // ✅ AJOUTÉ (28 août 2026, demande Paul — "après le
            // correction... j'ai fait retour au bon de travail" — le
            // fichier "(2)" a quand même été créé malgré le correctif) —
            // logs précis pour voir si la recherche trouve vraiment le
            // fichier existant, ou échoue silencieusement pour une
            // raison encore à identifier (permission, format de requête,
            // etc.).
            Log.i(TAG, "backupViaMediaStore: recherche fichier existant — DISPLAY_NAME=\"" + fileName + "\"");
            try (android.database.Cursor c = ctx.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection,
                    selection, selectionArgs, null)) {
                Log.i(TAG, "backupViaMediaStore: requête exécutée — curseur=" + (c != null)
                    + " count=" + (c != null ? c.getCount() : -1));
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID));
                    outUri = android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                    Log.i(TAG, "backupViaMediaStore: fichier existant TROUVÉ — id=" + id + " uri=" + outUri);
                } else {
                    Log.i(TAG, "backupViaMediaStore: aucun fichier existant trouvé pour ce nom — nouvelle insertion à suivre");
                }
            } catch (Exception e) {
                Log.w(TAG, "backupViaMediaStore: recherche fichier existant EXCEPTION: "
                    + e.getClass().getSimpleName() + " — " + e.getMessage());
            }

            if (outUri == null) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                outUri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            }
            if (outUri == null) {
                Log.w(TAG, "backupViaMediaStore: insert MediaStore a échoué pour " + fileName);
                return;
            }
            try (OutputStream out = ctx.getContentResolver().openOutputStream(outUri, "wt")) {
                if (out == null) {
                    Log.w(TAG, "backupViaMediaStore: output stream null pour " + fileName);
                    return;
                }
                out.write(bytes);
                out.flush();
            }
            Log.i(TAG, "backupViaMediaStore: OK — " + fileName);
        } catch (Exception e) {
            Log.w(TAG, "backupViaMediaStore ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.backupViaMediaStore", e); } catch (Exception ignored) {}
        }
    }

    // ✅ FIX (7 août 2026, demande Paul) — visibilité élargie, voir commentaire ci-dessus.
    static void backupViaLegacyFile(Context ctx, String fileName, byte[] bytes) {
        try {
            // Best-effort : si la permission legacy (Android 9-10) n'a pas été accordée,
            // on échoue silencieusement plutôt que de la redemander ici (pas d'Activity
            // disponible depuis ce contexte applicatif pour un prompt de permission).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int perm = ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
                if (perm != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "backupViaLegacyFile: permission WRITE_EXTERNAL_STORAGE non accordée — backup sauté pour "
                            + fileName);
                    return;
                }
            }
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File dest = new File(downloads, fileName);
            try (OutputStream out = new FileOutputStream(dest)) {
                out.write(bytes);
                out.flush();
            }
            Log.i(TAG, "backupViaLegacyFile: OK — " + fileName);
        } catch (Exception e) {
            Log.w(TAG, "backupViaLegacyFile ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.backupViaLegacyFile", e); } catch (Exception ignored) {}
        }
    }

    // =========================================================
    // Restauration (demandé 31 juillet 2026) — scanne Téléchargements pour les fichiers
    // filgo_livraison_*.json et réinsère ceux qui manquent dans LcrDeliveryStatusDb, en
    // PENDING pour qu'ils repartent automatiquement vers Dataverse via le mécanisme de
    // sync existant (triggerNow() + retry périodique). N'écrase JAMAIS une ligne déjà
    // présente localement (vérifié par ticket_no via getByTicketNo).
    // =========================================================

    public interface RestoreCallback {
        /** Appelé sur le thread d'arrière-plan une fois le scan terminé. */
        void onDone(int restored, int skippedAlreadyPresent, int failed, List<String> messages);
    }

    // =========================================================
    // ✅ AJOUTÉ (7 août 2026, demande Paul — "que fais-tu du fichier JSON
    // dans Téléchargements") — sur une BD VRAIMENT vierge (réinstallation,
    // BD corrompue), même le repli getLastDeliveryForSerial() de
    // RegisterTabFragment échouerait, puisque la BD elle-même est vide. Les
    // fichiers filgo_livraison_*.json, eux, SURVIVENT à ce scénario — c'est
    // exactement leur raison d'être (voir backupDeliveryAsync). Cette
    // méthode cherche, parmi tous les backups JSON présents, le plus RÉCENT
    // (par backup_ts) qui correspond au #série donné, et retourne son
    // wo_num — dernier filet de sécurité avant d'abandonner.
    // =========================================================
    public static String findMostRecentWoForSerialFromJsonBackups(Context ctx, String serialId) {
        try {
            List<String> messages = new ArrayList<>();
            List<byte[]> files = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? listBackupFilesMediaStore(ctx, messages)
                    : listBackupFilesLegacy(ctx, messages);

            String bestWoNum = null;
            long bestTs = -1;
            for (byte[] raw : files) {
                try {
                    JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                    String fileSerial = j.optString("serial_id", "");
                    if (!serialId.equalsIgnoreCase(fileSerial)) continue;
                    String woNum = j.optString("wo_num", "");
                    if (woNum.isEmpty()) continue;
                    long ts = j.optLong("backup_ts", 0L);
                    if (ts > bestTs) {
                        bestTs = ts;
                        bestWoNum = woNum;
                    }
                } catch (Exception ignored) {}
            }
            return bestWoNum;
        } catch (Exception e) {
            Log.w(TAG, "findMostRecentWoForSerialFromJsonBackups ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.findMostRecentWoForSerialFromJsonBackups", e); } catch (Exception ignored) {}
            return null;
        }
    }

    /** Callback pour cleanupOldBackupsAsync(). */
    public interface CleanupCallback {
        void onDone(int restored, int kept, int deleted, List<String> messages);
    }

    // =========================================================
    // ✅ AJOUTÉ (9 sept 2026, demande Paul — "j'ai tous les fichiers json
    // depuis ce matin, il faut garder que les trois dernières livraisons")
    // — trouvé, avec Paul : ces fichiers sont le VRAI filet de sécurité
    // (voir restoreAllAsync ci-dessus et findLatestRunningFlowingByWoNum)
    // pour une livraison pas encore confirmée synchronisée. Règle de
    // sécurité, confirmée avec Paul avant d'implémenter : un fichier
    // sync_status != SYNCED n'est JAMAIS supprimé, peu importe son âge —
    // seuls les fichiers DÉJÀ confirmés dans Dataverse (SYNCED) au-delà
    // des 3 livraisons les plus récentes sont retirés. Restaure d'abord
    // (même logique que restoreAllAsync) tout fichier PENDING pas encore
    // en BD locale — jamais de perte, même pour un fichier qui aurait été
    // manqué par la récupération normale.
    // =========================================================
    public static void cleanupOldBackupsAsync(Context ctx, int keepDeliveries, CleanupCallback cb) {
        // Bouton Support (action explicite de Paul) : comportement inchangé, règle locale seulement.
        cleanupOldBackupsAsync(ctx, keepDeliveries, null, true, cb);
    }

    /**
     * ✅ AJOUTÉ (16 oct 2026, demande Paul — "on valide aussi toujours avec Dataverse quand la
     * connexion internet est disponible") — validation Dataverse d'une livraison avant de
     * supprimer son JSON.
     */
    public interface DataverseChecker {
        /** TRUE = la livraison existe dans Dataverse ; FALSE = absente ; null = inconnu (hors ligne, HTTP ≠ 200, erreur). */
        Boolean existe(String serialId, int lcrnode, String ticketNo, String jobId);
        /** Appelé quand des lignes locales ont été remises en PENDING (absentes de Dataverse) : relancer le push. */
        void remisesEnPending(int n);
    }

    public static void cleanupOldBackupsAsync(Context ctx, int keepDeliveries, DataverseChecker checker,
                                              boolean suppressionLocaleSiInconnu, CleanupCallback cb) {
        new Thread(() -> {
            List<String> messages = new ArrayList<>();
            List<BackupFileRef> refs = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? listBackupFileRefsMediaStore(ctx, messages)
                    : listBackupFileRefsLegacy(ctx, messages);

            // Étape 0 — ✅ AJOUTÉ (19 nov 2026, demande Paul — « un coup que la livraison est complétée je n'ai plus besoin du json du
            // début ») : pour un job_id qui a DÉJÀ son fichier final (ticket_no renseigné, pas un armement), les fichiers
            // intermédiaires du même job_id (armement RUNNING_FLOWING, instantané sans ticket) sont supprimés. Jamais sans fichier
            // final présent ; avant la restauration pour qu'un armement ne ressuscite pas en ligne RUNNING_FLOWING.
            try {
                java.util.Map<String, String> finalParJob = new java.util.HashMap<>();
                for (BackupFileRef ref : refs) {
                    try {
                        JSONObject j0 = new JSONObject(new String(ref.content, StandardCharsets.UTF_8));
                        String jid = j0.optString("job_id", "");
                        String tk0 = j0.optString("ticket_no", "");
                        if (!jid.isEmpty() && !tk0.isEmpty() && !estJsonArmement(j0)) finalParJob.put(jid, tk0);
                    } catch (Exception ignored0) {}
                }
                List<BackupFileRef> retires = new ArrayList<>();
                for (BackupFileRef ref : refs) {
                    try {
                        JSONObject j0 = new JSONObject(new String(ref.content, StandardCharsets.UTF_8));
                        String jid = j0.optString("job_id", "");
                        if (jid.isEmpty() || !finalParJob.containsKey(jid)) continue;
                        boolean intermediaire = estJsonArmement(j0) || j0.optString("ticket_no", "").isEmpty();
                        if (intermediaire && ref.delete(ctx)) {
                            retires.add(ref);
                            messages.add("Supprimé (fichier de départ, livraison terminée) : job_id=" + jid + " ticket=" + finalParJob.get(jid));
                        }
                    } catch (Exception ignored0) {}
                }
                if (!retires.isEmpty()) {
                    refs.removeAll(retires);
                    Log.i(TAG, "cleanup étape 0 : " + retires.size() + " fichier(s) de départ supprimé(s) (fichier final présent)");
                }
            } catch (Exception eEtape0) {
                Log.w(TAG, "cleanup étape 0 ERR (non-bloquant): " + eEtape0.getMessage());
            }

            // Étape 1 — restaurer en BD locale tout PENDING pas encore présent,
            // avant de toucher à quoi que ce soit — jamais de perte.
            int restored = 0;
            int restoredPending = 0;
            LcrDeliveryStatusDb lcrDb = new LcrDeliveryStatusDb(ctx.getApplicationContext());
            try {
                for (BackupFileRef ref : refs) {
                    try {
                        JSONObject j = new JSONObject(new String(ref.content, StandardCharsets.UTF_8));
                        String ticketNo = j.optString("ticket_no", "");
                        String woNum = j.optString("wo_num", "");
                        final boolean armementJson = estJsonArmement(j); // FIX 13 nov 2026
                        if ((ticketNo.isEmpty() && !armementJson) || woNum.isEmpty()) continue;
                        // ✅ CORRIGÉ (16 oct 2026, demande Paul) — présence testée par ticket_no ET #série
                        // du registre (le numéro de ticket est propre à chaque registre).
                        // FIX 13 nov 2026 : un JSON d'armement se teste par job_id (identité réelle).
                        if (armementJson) {
                            if (lcrDb.getByJobId(j.optString("job_id", "")) != null) continue; // déjà présent
                        } else if (lcrDb.getByTicketNoAndSerial(ticketNo, j.optString("serial_id", "")) != null) continue; // déjà présent

                        ContentValues cv = new ContentValues();
                        cv.put(LcrDeliveryStatusDb.COL_WO_NUM, woNum);
                        cv.put(LcrDeliveryStatusDb.COL_WO_ID_GUID, j.optString("wo_id_guid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_STOPID, j.optString("stopid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_PRODUCTID, j.optString("productid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_TICKET_NO, ticketNo);
                        cv.put(LcrDeliveryStatusDb.COL_SALE_NO, j.optString("sale_no", ""));
                        cv.put(LcrDeliveryStatusDb.COL_NET_L, j.optDouble("net_l", 0.0));
                        cv.put(LcrDeliveryStatusDb.COL_GROSS_L, j.optDouble("gross_l", 0.0));
                        cv.put(LcrDeliveryStatusDb.COL_SERIAL_ID, j.optString("serial_id", ""));
                        cv.put(LcrDeliveryStatusDb.COL_LCRNODE, j.optInt("lcrnode", 0));
                        cv.put(LcrDeliveryStatusDb.COL_TYPE, LcrDeliveryStatusDb.TYPE_ORIGINAL);
                        cv.put(LcrDeliveryStatusDb.COL_SOURCE, "RESTORE_CLEANUP");
                        cv.put(LcrDeliveryStatusDb.COL_STOP_TYPE, "LIVRAISON");
                        if (armementJson) { // FIX 13 nov 2026 — jamais poussé à 0 L ; finalisé par lecture du registre
                            cv.put(LcrDeliveryStatusDb.COL_STOP_TYPE, "RUNNING_FLOWING");
                            cv.put(LcrDeliveryStatusDb.COL_JOB_ID, j.optString("job_id", ""));
                        }
                        // ✅ CORRIGÉ (16 oct 2026, demande Paul) — respecte le sync_status du JSON
                        // (comme restoreAllAsync) : un fichier SYNCED n'est pas re-poussé à
                        // Dataverse ; tout le reste repart en PENDING pour être synchronisé.
                        boolean jsonSynced = "SYNCED".equals(j.optString("sync_status", ""));
                        cv.put(LcrDeliveryStatusDb.COL_SYNC_STATUS,
                                jsonSynced ? LcrDeliveryStatusDb.SYNC_SYNCED : LcrDeliveryStatusDb.SYNC_PENDING);
                        cv.put(LcrDeliveryStatusDb.COL_PAYLOAD_JSON, j.optString("payload_complet", ""));
                        // ✅ CORRIGÉ (21 oct 2026, demande Paul — boucle sans fin dans le logcat : 75 cycles en
                        // 27 s) — l'INSERT refusé par UNIQUE(wo_num, ticket_no) retourne -1 (ON CONFLICT IGNORE)
                        // mais était quand même compté « restauré » et « PENDING restauré » : triggerNow()
                        // relançait la sync, qui relançait ce nettoyage, qui retentait le même JSON, etc.
                        // Maintenant on ne compte et on ne relance la sync QUE si une ligne a vraiment été créée.
                        long idRestaure = lcrDb.insertDelivery(cv);
                        if (idRestaure <= 0) {
                            messages.add("Restauration ignorée (ticket déjà pris dans la BD) : ticket=" + ticketNo + " wo=" + woNum);
                            continue;
                        }
                        if (!jsonSynced) restoredPending++;
                        restored++;
                        messages.add("Restauré avant nettoyage : ticket=" + ticketNo + " wo=" + woNum);
                    } catch (Exception ignored) {}
                }
            } finally {
                try { lcrDb.close(); } catch (Exception ignored) {}
            }

            // ✅ AJOUTÉ (16 oct 2026, demande Paul) — des fichiers PENDING viennent d'être remis en
            // BD locale : lancer la sync pour qu'ils partent vers Dataverse.
            if (restoredPending > 0) {
                try { com.pa.lcrdemo.dataverse.DeliverySyncScheduler.triggerNow(ctx.getApplicationContext()); }
                catch (Exception ignoredTrig) {}
            }

            // Étape 2 — ne garder, parmi les SYNCED seulement, que les N livraisons
            // les plus récentes. Jamais un fichier PENDING.
            // ✅ CORRIGÉ (16 oct 2026, demande Paul) — un fichier compte comme SYNCED si son JSON
            // le dit OU si la ligne BD du même wo_num + ticket_no est SYNCED (réécriture du JSON
            // ratée). L'ordre de récence vient de ts_created_ms de la ligne BD quand elle existe
            // (backup_ts est remis à "maintenant" à chaque réécriture post-sync, il ne reflète
            // donc pas la date de la livraison).
            java.util.TreeMap<Long, List<BackupFileRef>> syncedByTs = new java.util.TreeMap<>(java.util.Collections.reverseOrder());
            java.util.Set<String> ticketsVus = new java.util.HashSet<>();
            LcrDeliveryStatusDb lcrDb2 = new LcrDeliveryStatusDb(ctx.getApplicationContext());
            try {
                for (BackupFileRef ref : refs) {
                    try {
                        JSONObject j = new JSONObject(new String(ref.content, StandardCharsets.UTF_8));
                        String tk = j.optString("ticket_no", "");
                        String serial = j.optString("serial_id", "").trim();
                        LcrDeliveryStatusDb.DeliveryRow row = tk.isEmpty() ? null : lcrDb2.getByTicketNoAndSerial(tk, serial);
                        boolean dbSynced = row != null && LcrDeliveryStatusDb.SYNC_SYNCED.equals(row.syncStatus);
                        if (!"SYNCED".equals(j.optString("sync_status", "")) && !dbSynced) continue; // jamais touché

                        // Récence = date de FIN de la livraison lue dans le JSON lui-même
                        // (payload_complet.result.end_ms, sinon start_ms). Ne dépend ni de
                        // backup_ts (remis à "maintenant" à chaque réécriture post-sync) ni de
                        // ts_created_ms (remis à "maintenant" pour une ligne restaurée).
                        long ts = 0L;
                        try {
                            JSONObject pl = new JSONObject(j.optString("payload_complet", "{}"));
                            JSONObject res = pl.optJSONObject("result");
                            if (res != null) {
                                ts = res.optLong("end_ms", 0L);
                                if (ts <= 0L) ts = res.optLong("start_ms", 0L);
                            }
                        } catch (Exception ignoredPayload) {}
                        if (ts <= 0L && row != null) ts = row.tsCreatedMs;
                        if (ts <= 0L) ts = j.optLong("backup_ts", 0L);
                        syncedByTs.computeIfAbsent(ts, k -> new ArrayList<>()).add(ref);

                        // Une livraison = #série + ticket_no. Sans ticket : le fichier compte
                        // comme sa propre livraison (jamais un fichier "gratuit").
                        ref.serialId = serial;
                        ref.ticketReel = tk;
                        ref.jobId = j.optString("job_id", "");
                        ref.lcrnode = j.optInt("lcrnode", 0);
                        ref.ticketNo = tk.isEmpty()
                                ? ("sans-ticket#" + System.identityHashCode(ref))
                                : (serial + "|" + tk);
                    } catch (Exception ignored) {}
                }
            } finally {
                try { lcrDb2.close(); } catch (Exception ignored) {}
            }

            int kept = 0, deleted = 0, requeued = 0, gardesInconnu = 0;
            boolean dataverseIndispo = false; // dès qu'une réponse est "inconnu", on n'interroge plus (évite les délais en cascade hors ligne)
            for (java.util.Map.Entry<Long, List<BackupFileRef>> entry : syncedByTs.entrySet()) {
                for (BackupFileRef ref : entry.getValue()) {
                    boolean dejaCompteAvant = ref.ticketNo != null && ticketsVus.contains(ref.ticketNo);
                    if (dejaCompteAvant || ticketsVus.size() < keepDeliveries) {
                        if (ref.ticketNo != null && !ref.ticketNo.isEmpty()) ticketsVus.add(ref.ticketNo);
                        kept++;
                        continue;
                    }
                    // Au-delà des N plus récents : validation Dataverse avant suppression.
                    Boolean existe = null;
                    if (checker != null && !dataverseIndispo) {
                        try { existe = checker.existe(ref.serialId, ref.lcrnode, ref.ticketReel, ref.jobId); }
                        catch (Exception eChk) { existe = null; }
                        if (existe == null) dataverseIndispo = true;
                    }
                    if (Boolean.TRUE.equals(existe)) {
                        if (ref.delete(ctx)) {
                            deleted++;
                            messages.add("Supprimé (confirmé dans Dataverse, au-delà des " + keepDeliveries + " dernières) : ticket=" + ref.ticketNo);
                        }
                    } else if (Boolean.FALSE.equals(existe)) {
                        // Marqué SYNCED localement mais ABSENT de Dataverse : fichier gardé, ligne remise en PENDING.
                        LcrDeliveryStatusDb dRq = new LcrDeliveryStatusDb(ctx.getApplicationContext());
                        try { if (dRq.remettreEnPending(ref.ticketReel, ref.serialId) > 0) requeued++; }
                        finally { try { dRq.close(); } catch (Exception ignored) {} }
                        kept++;
                        messages.add("ABSENT de Dataverse — fichier gardé, remis en PENDING : serie=" + ref.serialId + " ticket=" + ref.ticketReel);
                    } else if (suppressionLocaleSiInconnu) {
                        if (ref.delete(ctx)) {
                            deleted++;
                            messages.add("Supprimé (règle locale SYNCED, au-delà des " + keepDeliveries + " dernières) : ticket=" + ref.ticketNo);
                        }
                    } else {
                        // Dataverse non vérifiable maintenant (hors ligne / pas de jeton) : on garde,
                        // le nettoyage reprendra au retour d'Internet.
                        kept++;
                        gardesInconnu++;
                    }
                }
            }
            if (requeued > 0 && checker != null) {
                try { checker.remisesEnPending(requeued); } catch (Exception ignoredRq) {}
            }
            if (gardesInconnu > 0) {
                Log.i(TAG, "cleanup: " + gardesInconnu + " fichier(s) à supprimer gardés — Dataverse non vérifiable maintenant");
            }
            if (requeued > 0) {
                Log.w(TAG, "cleanup: " + requeued + " livraison(s) SYNCED localement mais ABSENTES de Dataverse — remises en PENDING");
            }

            final int fRestored = restored, fKept = kept, fDeleted = deleted;
            Log.i(TAG, "cleanupOldBackupsAsync: restauré=" + fRestored + " gardé=" + fKept + " supprimé=" + fDeleted);
            if (cb != null) cb.onDone(fRestored, fKept, fDeleted, messages);
        }, "LocalDeliveryCleanup").start();
    }

    // ✅ AJOUTÉ (16 oct 2026, demande Paul — "garder les trois derniers fichiers JSON synchronisés,
    // et si pas synchronisé s'assurer qu'il est dans la BD locale") — déclenchement AUTOMATIQUE de
    // cleanupOldBackupsAsync(3) : après une sync réussie et au démarrage. Un seul à la fois ; délai
    // pour laisser finir les réécritures de JSON post-sync (backupDeliveryAsync est asynchrone).
    // Heure de démarrage du nettoyage auto en cours (0 = aucun). Au-delà de 5 min on considère le
    // précédent perdu (thread mort avant son callback) et on autorise un nouveau nettoyage.
    private static final java.util.concurrent.atomic.AtomicLong cleanupAutoDebutMs =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /** Sans validation Dataverse (pas de jeton) : restaure seulement, ne supprime rien. */
    public static void cleanupAutoAsync(Context ctx, long delaiMs) {
        cleanupAutoAsync(ctx, delaiMs, null);
    }

    // ✅ AJOUTÉ (21 oct 2026, demande Paul — boucle sans fin) — garde-fou : au moins 30 s entre la FIN
    // d'un nettoyage auto et le suivant, quoi qu'il arrive (sync, restauration, etc.). Même si une autre
    // cause relançait un jour la chaîne sync → nettoyage → sync, elle ne pourrait plus tourner en rafale.
    private static final long CLEANUP_AUTO_INTERVALLE_MIN_MS = 30_000L;
    private static final java.util.concurrent.atomic.AtomicLong cleanupAutoFinMs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicInteger cleanupAutoRefusesConsecutifs =
            new java.util.concurrent.atomic.AtomicInteger(0);

    public static void cleanupAutoAsync(Context ctx, long delaiMs, DataverseChecker checker) {
        long maintenant = System.currentTimeMillis();
        long fin = cleanupAutoFinMs.get();
        if (fin != 0L && maintenant - fin < CLEANUP_AUTO_INTERVALLE_MIN_MS) {
            int n = cleanupAutoRefusesConsecutifs.incrementAndGet();
            // Une seule trace par rafale (au 1er refus puis tous les 50), pour ne pas inonder Support.
            if (n == 1 || n % 50 == 0) {
                try { com.pa.lcr.lcp.log.LogBus.api(0, "[BOUCLE-NETTOYAGE] nettoyage JSON auto demandé moins de "
                    + (CLEANUP_AUTO_INTERVALLE_MIN_MS / 1000) + " s après le précédent — ignoré (" + n + " demande(s) ignorée(s))"); }
                catch (Exception ignoredLb) {}
            }
            return;
        }
        long debut = cleanupAutoDebutMs.get();
        if (debut != 0L && maintenant - debut < 5L * 60L * 1000L) return;
        if (!cleanupAutoDebutMs.compareAndSet(debut, maintenant)) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                try { Thread.sleep(delaiMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                cleanupOldBackupsAsync(app, 1, checker, false, (restored, kept, deleted, messages) -> { // 19 nov 2026 : on garde le dernier JSON SYNCED jusqu'à la prochaine livraison (le 13 nov : 0 = tout supprimer dès confirmation Dataverse). Jamais un non-SYNCED, jamais sans confirmation
                    cleanupAutoDebutMs.set(0L);
                    cleanupAutoFinMs.set(System.currentTimeMillis());
                    cleanupAutoRefusesConsecutifs.set(0);
                    Log.i(TAG, "cleanupAuto: restauré=" + restored + " gardé=" + kept + " supprimé=" + deleted);
                });
            } catch (Exception e) {
                cleanupAutoDebutMs.set(0L);
                cleanupAutoFinMs.set(System.currentTimeMillis());
                Log.w(TAG, "cleanupAuto ERR (non-bloquant): " + e.getMessage());
            }
        }, "LocalDeliveryCleanupAuto").start();
    }

    /** Référence à un fichier de backup — contenu + moyen de le supprimer, selon Android Q+ ou legacy. */
    private static final class BackupFileRef {
        final Uri uri;      // MediaStore (Android Q+)
        final File file;    // legacy (Android 9-10)
        final byte[] content;
        String ticketNo;    // rempli après parsing, pour le regroupement
        String serialId = "";   // champs lus du JSON, pour la validation Dataverse
        String ticketReel = "";
        String jobId = "";
        int lcrnode = 0;
        BackupFileRef(Uri uri, File file, byte[] content) { this.uri = uri; this.file = file; this.content = content; }
        boolean delete(Context ctx) {
            try {
                if (uri != null) return ctx.getContentResolver().delete(uri, null, null) > 0;
                if (file != null) return file.delete();
            } catch (Exception ignored) {}
            return false;
        }
    }

    private static List<BackupFileRef> listBackupFileRefsMediaStore(Context ctx, List<String> messages) {
        List<BackupFileRef> out = new ArrayList<>();
        try {
            String[] projection = { MediaStore.MediaColumns._ID };
            String selection = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
            String[] selectionArgs = { "filgo_livraison_%.json" };
            try (Cursor c = ctx.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, null)) {
                if (c == null) { messages.add("Requête MediaStore a retourné null"); return out; }
                int idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
                while (c.moveToNext()) {
                    long id = c.getLong(idCol);
                    Uri fileUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, String.valueOf(id));
                    try (InputStream in = ctx.getContentResolver().openInputStream(fileUri)) {
                        if (in == null) continue;
                        byte[] raw = readAll(in);
                        if (memeEnvironnement(ctx, raw)) out.add(new BackupFileRef(fileUri, null, raw));
                    } catch (Exception e) {
                        messages.add("Lecture échouée pour un fichier MediaStore : " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            messages.add("listBackupFileRefsMediaStore ERR: " + e.getMessage());
            Log.w(TAG, "listBackupFileRefsMediaStore ERR: " + e.getMessage());
        }
        return out;
    }

    private static List<BackupFileRef> listBackupFileRefsLegacy(Context ctx, List<String> messages) {
        List<BackupFileRef> out = new ArrayList<>();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int perm = ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE);
                if (perm != PackageManager.PERMISSION_GRANTED) {
                    messages.add("Permission READ_EXTERNAL_STORAGE non accordée — nettoyage impossible");
                    return out;
                }
            }
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File[] matches = downloads.listFiles((dir, name) ->
                    name.startsWith("filgo_livraison_") && name.endsWith(".json"));
            if (matches == null) return out;
            for (File f : matches) {
                try (InputStream in = new java.io.FileInputStream(f)) {
                    byte[] raw = readAll(in);
                    if (memeEnvironnement(ctx, raw)) out.add(new BackupFileRef(null, f, raw));
                } catch (Exception e) {
                    messages.add("Lecture échouée pour " + f.getName() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            messages.add("listBackupFileRefsLegacy ERR: " + e.getMessage());
            Log.w(TAG, "listBackupFileRefsLegacy ERR: " + e.getMessage());
        }
        return out;
    }

    /**
     * FIX 13 nov 2026 (demande Paul — livraison 436) : un JSON écrit à l'ARMEMENT (statut RUNNING_FLOWING,
     * aucun « result », net 0) est l'identité d'une livraison en cours, pas une livraison terminée. Restauré
     * comme une ligne LIVRAISON normale, il repartirait vers Dataverse avec 0 L. Il doit revenir comme ligne
     * RUNNING_FLOWING avec son job_id : jamais poussée, retrouvée par getRunningFlowingSafetyNet() et
     * finalisée avec les vraies valeurs lues sur le registre.
     */
    static boolean estJsonArmement(JSONObject j) {
        try {
            if (j.optString("job_id", "").isEmpty()) return false;
            JSONObject pl = new JSONObject(j.optString("payload_complet", "{}"));
            return "RUNNING_FLOWING".equals(pl.optString("status", "")) && !pl.has("result");
        } catch (Exception e) {
            return false;
        }
    }

    public static void restoreAllAsync(Context ctx, RestoreCallback cb) {
        new Thread(() -> {
            List<String> messages = new ArrayList<>();
            int restored = 0, skipped = 0, failed = 0;

            List<byte[]> files = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? listBackupFilesMediaStore(ctx, messages)
                    : listBackupFilesLegacy(ctx, messages);

            LcrDeliveryStatusDb lcrDb = new LcrDeliveryStatusDb(ctx.getApplicationContext());
            try {
                for (byte[] raw : files) {
                    try {
                        JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                        String ticketNo = j.optString("ticket_no", "");
                        String woNum = j.optString("wo_num", "");
                        String jobIdRestore = j.optString("job_id", "");
                        // ✅ CORRIGÉ (21 sept 2026, demande Paul —
                        // "#delivery-uid est créé à partir de wo +
                        // ticket_number, lu du champ 23 si impression
                        // obligatoire, sinon champ 22") — trouvé : en
                        // impression obligatoire, ticket_no reste
                        // délibérément vide tout le flux, jusqu'à
                        // l'impression réussie. Exiger ticket_no non vide
                        // ici rejetait complètement la reprise d'une
                        // livraison de ce type interrompue avant
                        // l'impression — alors que jobId, lui, est
                        // toujours connu dès l'armement. jobId est
                        // maintenant la condition d'admission ; ticket_no
                        // reste utile mais n'est plus une condition
                        // bloquante.
                        if (jobIdRestore.isEmpty() || woNum.isEmpty()) {
                            failed++;
                            messages.add("Fichier ignoré — job_id ou wo_num vide");
                            continue;
                        }

                        // ✅ CORRIGÉ (même demande) — le repli anti-doublon
                        // s'ancrait sur ticket_no, qui peut être partagé
                        // par erreur entre deux livraisons différentes
                        // (confirmé ce soir : même sale_number "260"
                        // collé sur deux jobId distincts avant la
                        // correction de la stabilisation). jobId est
                        // l'identité réelle et unique de la livraison —
                        // getByJobId() déjà existant, réutilisé ici.
                        LcrDeliveryStatusDb.DeliveryRow existing = lcrDb.getByJobId(jobIdRestore);
                        if (existing != null) {
                            skipped++;
                            continue; // déjà présent localement — ne jamais écraser
                        }

                        // ✅ CORRIGÉ (21 sept 2026, demande Paul — "dans
                        // le réel si c'est synced on ne l'envoie pas à
                        // Dataverse donc importe tout on laissons le
                        // processus de sync faire sa job") — importe
                        // TOUT (historique local complet, utile pour
                        // BTN-RETOUR-WO/CUMUL-WO/etc.), avec le VRAI
                        // sync_status du JSON — jamais forcé à PENDING
                        // sans raison. Une ligne SYNCED reste SYNCED
                        // (jamais repoussée par LcrDeliverySync, qui ne
                        // pousse que sync_status=PENDING) ; une ligne
                        // PENDING reste PENDING (protégée par
                        // findExistingDataverseId — filgo_name — avant
                        // chaque POST, même en cas de doublon).
                        String syncStatusJson = j.optString("sync_status", LcrDeliveryStatusDb.SYNC_PENDING);

                        ContentValues cv = new ContentValues();
                        cv.put(LcrDeliveryStatusDb.COL_WO_NUM, woNum);
                        cv.put(LcrDeliveryStatusDb.COL_WO_ID_GUID, j.optString("wo_id_guid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_STOPID, j.optString("stopid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_PRODUCTID, j.optString("productid", ""));
                        cv.put(LcrDeliveryStatusDb.COL_TICKET_NO, ticketNo);
                        cv.put(LcrDeliveryStatusDb.COL_SALE_NO, j.optString("sale_no", ""));
                        cv.put(LcrDeliveryStatusDb.COL_NET_L, j.optDouble("net_l", 0.0));
                        cv.put(LcrDeliveryStatusDb.COL_GROSS_L, j.optDouble("gross_l", 0.0));
                        cv.put(LcrDeliveryStatusDb.COL_SERIAL_ID, j.optString("serial_id", ""));
                        cv.put(LcrDeliveryStatusDb.COL_LCRNODE, j.optInt("lcrnode", 0));
                        cv.put(LcrDeliveryStatusDb.COL_TYPE, LcrDeliveryStatusDb.TYPE_ORIGINAL);
                        cv.put(LcrDeliveryStatusDb.COL_SOURCE, "RESTORE_BACKUP");
                        cv.put(LcrDeliveryStatusDb.COL_STOP_TYPE, "LIVRAISON");
                        if (estJsonArmement(j)) { // FIX 13 nov 2026 — voir estJsonArmement()
                            cv.put(LcrDeliveryStatusDb.COL_STOP_TYPE, "RUNNING_FLOWING");
                            cv.put(LcrDeliveryStatusDb.COL_JOB_ID, jobIdRestore);
                        }
                        cv.put(LcrDeliveryStatusDb.COL_SYNC_STATUS, syncStatusJson);
                        cv.put(LcrDeliveryStatusDb.COL_PAYLOAD_JSON, j.optString("payload_complet", ""));

                        long newId = lcrDb.insertDelivery(cv);
                        restored++;
                        messages.add("Restauré (" + syncStatusJson + ") : ticket=" + ticketNo + " wo=" + woNum + " (id=" + newId + ")");
                        Log.i(TAG, "restoreAllAsync: ticket=" + ticketNo + " restauré (" + syncStatusJson + ") id=" + newId);
                    } catch (Exception e) {
                        failed++;
                        messages.add("Erreur sur un fichier : " + e.getMessage());
                        Log.w(TAG, "restoreAllAsync: erreur parsing fichier: " + e.getMessage());
                        try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.restoreAllAsync", e); } catch (Exception ignored) {}
                    }
                }
            } finally {
                try { lcrDb.close(); } catch (Exception ignored) {}
            }

            final int fRestored = restored, fSkipped = skipped, fFailed = failed;
            if (cb != null) cb.onDone(fRestored, fSkipped, fFailed, messages);
        }, "LocalDeliveryRestore").start();
    }

    private static List<byte[]> listBackupFilesMediaStore(Context ctx, List<String> messages) {
        List<byte[]> out = new ArrayList<>();
        try {
            String[] projection = { MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME };
            String selection = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
            String[] selectionArgs = { "filgo_livraison_%.json" };

            try (Cursor c = ctx.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, null)) {
                if (c == null) {
                    messages.add("Requête MediaStore a retourné null");
                    return out;
                }
                int idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
                while (c.moveToNext()) {
                    long id = c.getLong(idCol);
                    Uri fileUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, String.valueOf(id));
                    try (InputStream in = ctx.getContentResolver().openInputStream(fileUri)) {
                        if (in == null) continue;
                        byte[] raw = readAll(in);
                        if (memeEnvironnement(ctx, raw)) out.add(raw);
                    } catch (Exception e) {
                        messages.add("Lecture échouée pour un fichier MediaStore : " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            messages.add("listBackupFilesMediaStore ERR: " + e.getMessage());
            Log.w(TAG, "listBackupFilesMediaStore ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.listBackupFilesMediaStore", e); } catch (Exception ignored) {}
        }
        // Après une RÉINSTALLATION, MediaStore ne rend pas les fichiers créés par
        // l'installation précédente (propriétaire perdu). Avec « Accès à tous les
        // fichiers » (MANAGE_EXTERNAL_STORAGE) on les lit directement dans Téléchargements.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                File[] fichiers = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        .listFiles((dir, name) -> name.startsWith("filgo_livraison_") && name.endsWith(".json"));
                if (fichiers != null) {
                    java.util.Set<String> deja = new java.util.HashSet<>();
                    for (byte[] b : out) deja.add(new String(b, StandardCharsets.UTF_8));
                    int ajoutes = 0;
                    for (File f : fichiers) {
                        try (InputStream in = new java.io.FileInputStream(f)) {
                            byte[] raw = readAll(in);
                            if (memeEnvironnement(ctx, raw) && deja.add(new String(raw, StandardCharsets.UTF_8))) { out.add(raw); ajoutes++; }
                        } catch (Exception e) {
                            messages.add("Lecture directe échouée " + f.getName() + ": " + e.getMessage());
                        }
                    }
                    messages.add("accès complet aux fichiers: +" + ajoutes + " fichier(s) hors MediaStore");
                }
            } else {
                messages.add("accès complet aux fichiers NON accordé");
            }
        } catch (Exception e) {
            messages.add("lecture directe ERR: " + e.getMessage());
        }
        return out;
    }

    /** Trace visible dans les logs Support : combien de JSON lisibles (0 = fichiers d'une install précédente inaccessibles). */
    private static void logListing(int nb, List<String> messages) {
        try {
            com.pa.lcr.lcp.log.LogBus.api(0, "[BACKUP-JSON] fichiers lisibles=" + nb
                + (messages.isEmpty() ? "" : " — " + messages));
        } catch (Exception ignored) {}
    }

    private static List<byte[]> listBackupFilesLegacy(Context ctx, List<String> messages) {
        List<byte[]> out = new ArrayList<>();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                int perm = ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE);
                if (perm != PackageManager.PERMISSION_GRANTED) {
                    messages.add("Permission READ_EXTERNAL_STORAGE non accordée — restauration impossible");
                    return out;
                }
            }
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File[] matches = downloads.listFiles((dir, name) ->
                    name.startsWith("filgo_livraison_") && name.endsWith(".json"));
            if (matches == null) return out;
            for (File f : matches) {
                try (InputStream in = new java.io.FileInputStream(f)) {
                    byte[] raw = readAll(in);
                    if (memeEnvironnement(ctx, raw)) out.add(raw);
                } catch (Exception e) {
                    messages.add("Lecture échouée pour " + f.getName() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            messages.add("listBackupFilesLegacy ERR: " + e.getMessage());
            Log.w(TAG, "listBackupFilesLegacy ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.listBackupFilesLegacy", e); } catch (Exception ignored) {}
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
        return buffer.toByteArray();
    }

    // =========================================================
    // ✅ FIX (6 août 2026, demande Paul — "considérer la charge imposée sur la
    // tablette... entretien systématique pour conserver les 7 derniers
    // jours") — ces fichiers backup n'étaient JAMAIS nettoyés, s'accumulant
    // indéfiniment dans Téléchargements. Purge PRUDENTE : ne supprime un
    // fichier de plus de 7 jours QUE si la livraison correspondante est
    // confirmée SYNCED dans la BD locale (le filet de sécurité original —
    // survivre à une désinstallation avant sync — reste intact pour tout ce
    // qui n'est pas encore confirmé synchronisé, peu importe son âge).
    // =========================================================
    public static void purgeOldSyncedBackupsAsync(Context ctx, int days) {
        new Thread(() -> purgeOldSyncedBackups(ctx, days), "LocalDeliveryBackupPurge").start();
    }

    /** Candidat à la purge : fichier JSON déjà lu, avec sa date et son état SYNCED en BD locale. */
    private static final class PurgeCand {
        final Uri uri; final File file; final String name; final long ts; final boolean synced;
        PurgeCand(Uri uri, File file, String name, long ts, boolean synced) {
            this.uri = uri; this.file = file; this.name = name; this.ts = ts; this.synced = synced;
        }
    }

    // ✅ CORRIGÉ (19 nov 2026, demande Paul — « il devait toujours en garder un en arrière jusqu'à ce qu'il y ait une nouvelle
    // livraison ») — la purge des 7 jours ne supprime plus le fichier SYNCED le PLUS RÉCENT : il reste jusqu'à ce qu'une nouvelle
    // livraison synchronisée le remplace. Les non-SYNCED ne sont jamais touchés (inchangé).
    private static void purgeOldSyncedBackups(Context ctx, int days) {
        long cutoffMs = System.currentTimeMillis() - (days * 24L * 60L * 60L * 1000L);
        List<String> messages = new ArrayList<>();
        int deleted = 0, kept = 0, errors = 0;
        List<PurgeCand> cands = new ArrayList<>();

        LcrDeliveryStatusDb lcrDb = new LcrDeliveryStatusDb(ctx.getApplicationContext());
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    String[] projection = { MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME };
                    String selection = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
                    String[] selectionArgs = { "filgo_livraison_%.json" };
                    try (Cursor c = ctx.getContentResolver().query(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, null)) {
                        if (c == null) return;
                        int idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
                        int nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME);
                        while (c.moveToNext()) {
                            long id = c.getLong(idCol);
                            String name = c.getString(nameCol);
                            Uri fileUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, String.valueOf(id));
                            try {
                                byte[] raw;
                                try (InputStream in = ctx.getContentResolver().openInputStream(fileUri)) {
                                    if (in == null) { errors++; continue; }
                                    raw = readAll(in);
                                }
                                JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                                if (!memeEnvironnement(ctx, j)) continue; // autre environnement : ni lu, ni purgé
                                String ticketNo = j.optString("ticket_no", "");
                                LcrDeliveryStatusDb.DeliveryRow row = ticketNo.isEmpty() ? null : lcrDb.getByTicketNo(ticketNo);
                                boolean synced = row != null && LcrDeliveryStatusDb.SYNC_SYNCED.equals(row.syncStatus);
                                cands.add(new PurgeCand(fileUri, null, name, j.optLong("backup_ts", 0L), synced));
                            } catch (Exception e) {
                                errors++;
                                messages.add(name + ": " + e.getMessage());
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "purgeOldSyncedBackups (MediaStore) ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.purgeOldSyncedBackups", e); } catch (Exception ignored) {}
                }
            } else {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        int perm = ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
                        if (perm != PackageManager.PERMISSION_GRANTED) return;
                    }
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File[] matches = downloads.listFiles((dir, name) ->
                            name.startsWith("filgo_livraison_") && name.endsWith(".json"));
                    if (matches == null) return;
                    for (File f : matches) {
                        try {
                            byte[] raw;
                            try (InputStream in = new java.io.FileInputStream(f)) { raw = readAll(in); }
                            JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                            if (!memeEnvironnement(ctx, j)) continue; // autre environnement : ni lu, ni purgé
                            String ticketNo = j.optString("ticket_no", "");
                            LcrDeliveryStatusDb.DeliveryRow row = ticketNo.isEmpty() ? null : lcrDb.getByTicketNo(ticketNo);
                            boolean synced = row != null && LcrDeliveryStatusDb.SYNC_SYNCED.equals(row.syncStatus);
                            cands.add(new PurgeCand(null, f, f.getName(), j.optLong("backup_ts", 0L), synced));
                        } catch (Exception e) {
                            errors++;
                            messages.add(f.getName() + ": " + e.getMessage());
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "purgeOldSyncedBackups (legacy) ERR: " + e.getMessage()); try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.purgeOldSyncedBackups", e); } catch (Exception ignored) {}
                }
            }
        } finally {
            try { lcrDb.close(); } catch (Exception ignored) {}
        }

        // Le SYNCED le plus récent (toutes dates confondues) est protégé : « un en arrière » jusqu'à la prochaine livraison.
        PurgeCand protege = null;
        for (PurgeCand pc : cands) {
            if (pc.synced && (protege == null || pc.ts > protege.ts)) protege = pc;
        }
        for (PurgeCand pc : cands) {
            boolean expire = pc.ts != 0L && pc.ts < cutoffMs;
            if (!pc.synced || !expire || pc == protege) { kept++; continue; }
            try {
                boolean ok = pc.uri != null
                        ? ctx.getContentResolver().delete(pc.uri, null, null) > 0
                        : (pc.file != null && pc.file.delete());
                if (ok) deleted++; else errors++;
            } catch (Exception e) {
                errors++;
                messages.add(pc.name + ": " + e.getMessage());
            }
        }

        Log.i(TAG, "purgeOldSyncedBackups: supprimés=" + deleted + " conservés=" + kept
                + " erreurs=" + errors + (messages.isEmpty() ? "" : (" détail=" + messages)));
    }

    // =========================================================
    // Recherche ciblée par ticket_no (demandé 3 août 2026) — utilisée quand un
    // ticket_no donné par le registre est introuvable À LA FOIS en local
    // (LcrDeliveryStatusDb) ET sur Dataverse (pullDeliveryByTicket). Contrairement
    // à restoreAllAsync() qui restaure INCONDITIONNELLEMENT tous les backups
    // manquants, cette méthode ne cherche qu'UN ticket précis, et s'il existe
    // plusieurs fichiers backup pour ce même ticket (cas rare — plusieurs écritures
    // avant qu'un push Dataverse ait pu réussir), elle garde celui dont "backup_ts"
    // est le plus récent. Ne touche jamais la BD elle-même — l'appelant décide de
    // l'insertion (voir RegisterTabFragment.lookupWoForTicket()).
    // =========================================================

    /** Résultat d'une recherche backup ciblée par ticket_no. */
    public static class BackupMatch {
        public final JSONObject json;
        public final long backupTs;
        BackupMatch(JSONObject json, long backupTs) {
            this.json = json;
            this.backupTs = backupTs;
        }
    }

    /**
     * Cherche, parmi tous les backups JSON de Téléchargements, ceux dont
     * ticket_no == ticketNo, et retourne celui au backup_ts le plus élevé.
     * Retourne null si aucun backup ne correspond à ce ticket.
     */
    // ✅ AJOUTÉ (28 août 2026, demande Paul — "si on arrive dans une bd
    // vierge il faut le récupérer dans le json avant le running_flowing")
    // — trouvé : getRunningFlowingSafetyNet() (LcrDeliveryStatusDb) ne
    // cherche que dans la BD LOCALE — vide sur une BD vierge (réinstall).
    // Cette fonction cherche directement dans les fichiers JSON (qui
    // survivent au réinstall, stockage externe) par wo_num — utile ici
    // précisément parce que ticket_no peut encore être inconnu à ce
    // stade (Field #23=0, avant même le premier repli sale_number).
    // Cherche spécifiquement un filet de sécurité jamais complété
    // (payload_complet contient "RUNNING_FLOWING", pas une vraie fin).
    public static BackupMatch findLatestRunningFlowingByWoNum(Context ctx, String woNum) {
        if (woNum == null || woNum.trim().isEmpty()) return null;

        List<String> messages = new ArrayList<>();
        List<byte[]> files = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ? listBackupFilesMediaStore(ctx, messages)
                : listBackupFilesLegacy(ctx, messages);
        logListing(files.size(), messages);

        BackupMatch best = null;
        for (byte[] raw : files) {
            try {
                JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                if (!woNum.equals(j.optString("wo_num", ""))) continue;
                String payloadComplet = j.optString("payload_complet", "");
                if (!payloadComplet.contains("RUNNING_FLOWING")) continue;

                long ts = j.optLong("backup_ts", 0L);
                if (best == null || ts > best.backupTs) {
                    best = new BackupMatch(j, ts);
                }
            } catch (Exception e) {
                Log.w(TAG, "findLatestRunningFlowingByWoNum: fichier ignoré (parsing) — " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.findLatestRunningFlowingByWoNum", e); } catch (Exception ignored) {}
            }
        }

        if (best == null) {
            Log.i(TAG, "findLatestRunningFlowingByWoNum: aucun filet de sécurité trouvé pour wo=" + woNum);
        } else {
            Log.i(TAG, "findLatestRunningFlowingByWoNum: match wo=" + woNum
                    + " backup_ts=" + best.backupTs);
        }
        return best;
    }

    /**
     * ✅ AJOUTÉ (18 sept 2026, demande Paul — "je n'ai pas le fichier json
     * de la fin de livraison" / preset/produit jamais récupérés sur BD
     * vierge) — trouvé, confirmé par log réel (log_bus_event) : sur une
     * BD vraiment vide, lookupWoForTicket() se saute lui-même dès que
     * l'état est déjà RUNNING_FLOWING ("livraison active, sauté") — un
     * vrai cercle vicieux, puisque c'est justement lookupWoForTicket()
     * qui devait remplir currentWoNum, et findLatestRunningFlowingByWoNum()
     * ci-dessus EXIGE un wo_num non vide pour chercher. Résultat : le
     * fichier JSON existe bel et bien sur le disque, mais n'est jamais
     * trouvé — confirmé par "[RECUP-RUNNING] aucune ligne filet de
     * sécurité trouvée". Cette variante cherche par #série+node à la
     * place — toujours connus dès la connexion au tab, même sans wo_num
     * résolu — pour casser ce cercle vicieux.
     */
    public static BackupMatch findLatestRunningFlowingBySerial(Context ctx, String serialId, int node) {
        if (serialId == null || serialId.trim().isEmpty()) return null;

        List<String> messages = new ArrayList<>();
        List<byte[]> files = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ? listBackupFilesMediaStore(ctx, messages)
                : listBackupFilesLegacy(ctx, messages);
        logListing(files.size(), messages);

        BackupMatch best = null;
        for (byte[] raw : files) {
            try {
                JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                if (!serialId.equals(j.optString("serial_id", ""))) continue;
                if (j.optInt("lcrnode", -1) != node) continue;
                String payloadComplet = j.optString("payload_complet", "");
                if (!payloadComplet.contains("RUNNING_FLOWING")) continue;

                long ts = j.optLong("backup_ts", 0L);
                if (best == null || ts > best.backupTs) {
                    best = new BackupMatch(j, ts);
                }
            } catch (Exception e) {
                Log.w(TAG, "findLatestRunningFlowingBySerial: fichier ignoré (parsing) — " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.findLatestRunningFlowingBySerial", e); } catch (Exception ignored) {}
            }
        }

        if (best == null) {
            Log.i(TAG, "findLatestRunningFlowingBySerial: aucun filet de sécurité trouvé pour serial=" + serialId + " node=" + node);
        } else {
            Log.i(TAG, "findLatestRunningFlowingBySerial: match serial=" + serialId + " node=" + node
                    + " backup_ts=" + best.backupTs);
        }
        return best;
    }

    public static BackupMatch findLatestByTicketNo(Context ctx, String ticketNo) {
        if (ticketNo == null || ticketNo.trim().isEmpty()) return null;

        List<String> messages = new ArrayList<>();
        List<byte[]> files = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ? listBackupFilesMediaStore(ctx, messages)
                : listBackupFilesLegacy(ctx, messages);
        logListing(files.size(), messages);

        BackupMatch best = null;
        for (byte[] raw : files) {
            try {
                JSONObject j = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                if (!ticketNo.equals(j.optString("ticket_no", ""))) continue;

                long ts = j.optLong("backup_ts", 0L);
                if (best == null || ts > best.backupTs) {
                    best = new BackupMatch(j, ts);
                }
            } catch (Exception e) {
                Log.w(TAG, "findLatestByTicketNo: fichier ignoré (parsing) — " + e.getMessage());
                try { com.pa.lcr.lcp.log.LogBus.err(0, "LocalDeliveryBackup.findLatestByTicketNo", e); } catch (Exception ignored) {}
            }
        }

        if (best == null) {
            Log.i(TAG, "findLatestByTicketNo: aucun backup trouvé pour ticket=" + ticketNo);
        } else {
            Log.i(TAG, "findLatestByTicketNo: match ticket=" + ticketNo
                    + " backup_ts=" + best.backupTs);
        }
        return best;
    }

    /**
     * Construit un ContentValues prêt pour LcrDeliveryStatusDb.insertDelivery(),
     * à partir du JSON d'un BackupMatch. Marque toujours SYNC_PENDING et
     * source=RESTORE_BACKUP — même convention que restoreAllAsync(), pour que
     * le service de sync existant (DeliverySyncScheduler/DeliverySyncWorker)
     * le pousse vers Dataverse au prochain triggerNow()/cycle périodique.
     */
    public static ContentValues toContentValues(JSONObject j) {
        ContentValues cv = new ContentValues();
        cv.put(LcrDeliveryStatusDb.COL_WO_NUM, j.optString("wo_num", ""));
        cv.put(LcrDeliveryStatusDb.COL_WO_ID_GUID, j.optString("wo_id_guid", ""));
        cv.put(LcrDeliveryStatusDb.COL_STOPID, j.optString("stopid", ""));
        cv.put(LcrDeliveryStatusDb.COL_PRODUCTID, j.optString("productid", ""));
        cv.put(LcrDeliveryStatusDb.COL_TICKET_NO, j.optString("ticket_no", ""));
        cv.put(LcrDeliveryStatusDb.COL_SALE_NO, j.optString("sale_no", ""));
        cv.put(LcrDeliveryStatusDb.COL_NET_L, j.optDouble("net_l", 0.0));
        cv.put(LcrDeliveryStatusDb.COL_GROSS_L, j.optDouble("gross_l", 0.0));
        cv.put(LcrDeliveryStatusDb.COL_SERIAL_ID, j.optString("serial_id", ""));
        cv.put(LcrDeliveryStatusDb.COL_LCRNODE, j.optInt("lcrnode", 0));
        // ✅ CORRIGÉ (28 août 2026, demande Paul — "mais avant original ou
        // annulé c'est bien ca" — confirmé, une vraie ligne devait exister
        // avec net=0/gross=0 ET le bon type) — trouvé : codé en dur à
        // TYPE_ORIGINAL, peu importe ce que le JSON de backup contenait
        // réellement. Une annulation restaurée après réinstall redevenait
        // une "vraie" livraison réussie. Préserve maintenant le type
        // exact du JSON (ANNULATION ou ORIGINAL) — ORIGINAL reste le repli
        // par défaut pour les anciens backups d'avant ce correctif, qui
        // n'avaient jamais ce champ "type" du tout.
        cv.put(LcrDeliveryStatusDb.COL_TYPE, j.optString("type", LcrDeliveryStatusDb.TYPE_ORIGINAL));
        cv.put(LcrDeliveryStatusDb.COL_SOURCE, "RESTORE_BACKUP");
        cv.put(LcrDeliveryStatusDb.COL_STOP_TYPE, "LIVRAISON");
        // ✅ CORRIGÉ (28 août 2026, demande Paul — "s'il y a eu un sync le
        // statut devrait lui aussi être sync et donc s'il est déjà dans
        // la bd on a normalement pas besoin") — trouvé : forçait
        // systématiquement PENDING à la restauration, IGNORANT le vrai
        // sync_status déjà présent dans le JSON — même si celui-ci disait
        // déjà SYNCED (confirmant que Dataverse avait déjà cette donnée
        // avant le crash/réinstall), on redéclenchait quand même un envoi
        // inutile. Respecte maintenant le vrai statut du JSON — PENDING
        // reste le repli par défaut pour les anciens backups qui
        // n'avaient jamais ce champ.
        cv.put(LcrDeliveryStatusDb.COL_SYNC_STATUS, j.optString("sync_status", LcrDeliveryStatusDb.SYNC_PENDING));
        cv.put(LcrDeliveryStatusDb.COL_PAYLOAD_JSON, j.optString("payload_complet", ""));
        return cv;
    }
}