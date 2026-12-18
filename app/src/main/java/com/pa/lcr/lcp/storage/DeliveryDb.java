package com.pa.lcr.lcp.storage;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

/**
 * SQLite DB for delivery traceability (API + UI).
 *
 * Rotation is handled by deleting old rows in delivery_summary (cascade to attempt/event).
 */
public class DeliveryDb extends SQLiteOpenHelper {

    public static final String DB_NAME = "lcr_delivery.db";

    // v1: base tables
    // v2: add time columns to delivery_summary + index
    // v3: add media_profile/media_event
    // v4: add structured error columns to delivery_event (event_level/event_code/event_where/detail_short)
    // v5: add truck_profile + truck_drift tables
    // v6: add active_delivery table (livraison courante persistée)
    // v7: add produit/preset/status to active_delivery
    // v8: add bt_signal table (perdue lors du revert à 3f79a08)
    // v9: add register_products table
    // v10: add is_propane, lcr_node to register_products
    // v11: add missing columns to bt_signal (mac, rssi_quality, source, io_errors, io_timeouts, io_latency_avg_ms)
    // v12: add known_tcp_device table (N-Port TCP mémorisés, équivalent BT paired pour raw TCP)
    // v13: add v_diagnostic_events view (chronologie unifiée pour le diagnostic intelligent — lecture seule, pas de migration de schéma)
    // v14: add api_trace table (REQ/RESP HTTP, attempt_id nullable/best-effort, PAS de FK stricte —
    //      delivery_event.attempt_id est NOT NULL + FK ON, donc les traces API orphelines ne peuvent
    //      pas y vivre; v_diagnostic_events étendue en UNION ALL avec api_trace)
    // v15: add diagnostic_rules table (moteur de règles, Phase 2 — plan diagnostic intelligent),
    //      seedée avec les 4 premières règles les plus fiables du plan (#1, #4, #5, #7)
    // v16: add incident_history table (boucle de rétroaction, Phase 3 — plan diagnostic intelligent).
    //      FK vers diagnostic_rules(rule_id) nullable (diagnostic manuel possible, rule_id=null)
    // v17: add log_bus_event table (persistance de LogBus — UI/API/IO_TX/IO_RX, demande Paul
    //      31 juillet 2026 : "tout persister"). Rotation par COUNT (garde les N plus récents)
    //      pour éviter la croissance illimitée vu le volume TX/RX potentiel.
    // v18: add sync_watermark (marque le dernier id synchronisé par table, pour la future
    //      sync périodique vers la BD support centrale — évite de repousser les mêmes lignes
    //      chaque soir) + diagnostic_match_history (persiste chaque résultat de
    //      DiagnosticRuleEngine, jusqu'ici calculé à la volée et jamais stocké — nécessaire
    //      pour calibrer les règles / futur agent IA, demande Paul 31 juillet 2026).
    // v29 (29 oct 2026, demande Paul) — imprimantes par citerne : table imprimante_citerne (citerne +
    //      format GRAND/PETIT + pilote + BT MAC, poussée au service d'impression) et colonnes
    //      citerne_guid / citerne_nom sur la fiche registre (lues dans Dataverse, jamais repoussées).
    // v30 (29 oct 2026) -- imprimante_citerne : une ligne par (citerne, cible) au lieu de (citerne, format) :
    //      autant d'imprimantes Bluetooth que voulu par citerne, une seule imprimante HTTP (registre).
    // v31 (30 oct 2026, demande Paul) -- copie locale des formulaires et des bannieres d'impression lues dans
    //      Dataverse (formulaire_impression avec le PDF en BLOB, banniere_impression avec le logo en BLOB). Dans cette
    //      BD pour etre dans l'export / la sauvegarde de lcr_delivery.db. Les formulaires sont envoyes au service
    //      d'impression (/print-form) ; les bannieres seulement gardees pour plus tard.
    public static final int DB_VERSION = 37;

    private static final String TAG = "DeliveryDb";

    // 10 dec 2026 (un fichier SQLite par environnement) : beaucoup de magasins (ApiTraceStore statique de
    // LcrDeliverySync, LogBusStore, fragments...) gardent leur DeliveryDb pendant des heures. Si un deeplink
    // change d'environnement entre-temps, ils continueraient a ecrire dans l'ancien fichier (constate dans
    // les BD du 10 dec : api_trace de PROD ecrite dans la BD DEV). Chaque acces compare donc le nom du fichier
    // de l'environnement courant a celui ouvert a la construction et, s'il a change, passe par l'instance du bon fichier.
    private static final java.util.concurrent.ConcurrentHashMap<String, DeliveryDb> PAR_NOM =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Context ctxApp;
    private final String nomOuvert;

    public DeliveryDb(Context context) {
        this(context, NomBd.pour(context, DB_NAME));
    }

    private DeliveryDb(Context context, String nomFichier) {
        super(context, nomFichier, null, DB_VERSION);
        this.ctxApp = context != null && context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.nomOuvert = nomFichier;
    }

    /** null = ce helper ouvre deja le fichier de l'environnement courant ; sinon l'instance du bon fichier. */
    private DeliveryDb autreEnvironnement() {
        if (ctxApp == null) return null;
        String n = NomBd.pour(ctxApp, DB_NAME);
        if (n.equals(nomOuvert)) return null;
        DeliveryDb d = PAR_NOM.get(n);
        if (d == null) {
            DeliveryDb nouveau = new DeliveryDb(ctxApp, n);
            d = PAR_NOM.putIfAbsent(n, nouveau);
            if (d == null) d = nouveau;
        }
        return d;
    }

    @Override
    public SQLiteDatabase getWritableDatabase() {
        DeliveryDb d = autreEnvironnement();
        return d != null ? d.getWritableDatabase() : super.getWritableDatabase();
    }

    @Override
    public SQLiteDatabase getReadableDatabase() {
        DeliveryDb d = autreEnvironnement();
        return d != null ? d.getReadableDatabase() : super.getReadableDatabase();
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
        try (Cursor c = db.rawQuery("PRAGMA journal_mode=WAL", null)) {
            // Optional: read mode returned
        } catch (Exception e) {
            Log.w(TAG, "WAL not enabled (fallback to default journal mode)", e);
        }
        try {
            db.execSQL("PRAGMA foreign_keys=ON;");
        } catch (Exception e) {
            Log.w(TAG, "PRAGMA foreign_keys=ON failed (FK may still be enabled)", e);
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createDeliveryTables(db);
        createMediaTables(db);
        createTruckTables(db);
        createActiveDeliveryTable(db);
        createBtSignalTable(db);
        createRegisterProductsTable(db);
        createKnownTcpDeviceTable(db);
        createRegistreTable(db);
        createImprimanteCiterneTable(db);
        createFormulaireImpressionTable(db);
        createBanniereImpressionTable(db);
        createEnteteUniteTable(db);
        DeeplinkHistoriqueStore.creerTable(db); // v37
        createDemandeSupportTable(db);
        createApiTraceTable(db);
        createDiagnosticEventsView(db);
        createDiagnosticRulesTable(db);
        seedDiagnosticRules(db);
        createIncidentHistoryTable(db);
        createLogBusEventTable(db);
        createSyncWatermarkTable(db);
        createDiagnosticMatchHistoryTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v2 columns
        if (oldVersion < 2) {
            addColumnIfMissing(db, "delivery_summary", "start_ms",    "INTEGER");
            addColumnIfMissing(db, "delivery_summary", "end_ms",      "INTEGER");
            addColumnIfMissing(db, "delivery_summary", "start_utc",   "TEXT");
            addColumnIfMissing(db, "delivery_summary", "end_utc",     "TEXT");
            addColumnIfMissing(db, "delivery_summary", "duration_ms", "INTEGER");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_summary_time ON delivery_summary(start_ms, end_ms);");
        }
        // v3 tables
        if (oldVersion < 3) {
            createMediaTables(db);
        }
        // v4 columns
        if (oldVersion < 4) {
            addColumnIfMissing(db, "delivery_event", "event_level",  "TEXT");
            addColumnIfMissing(db, "delivery_event", "event_code",   "TEXT");
            addColumnIfMissing(db, "delivery_event", "event_where",  "TEXT");
            addColumnIfMissing(db, "delivery_event", "detail_short", "TEXT");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_level_ts ON delivery_event(event_level, ts);");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_code_ts ON delivery_event(event_code, ts);");
        }
        // v5 tables
        if (oldVersion < 5) {
            createTruckTables(db);
        }
        // v6: active_delivery
        if (oldVersion < 6) {
            createActiveDeliveryTable(db);
        }
        // v7: produit/preset/status dans active_delivery
        if (oldVersion < 7) {
            addColumnIfMissing(db, "active_delivery", "produit",  "INTEGER");
            addColumnIfMissing(db, "active_delivery", "preset",   "REAL");
            addColumnIfMissing(db, "active_delivery", "status",   "TEXT");
            addColumnIfMissing(db, "active_delivery", "wo_id_guid", "TEXT");
        }
        // v8: bt_signal table
        if (oldVersion < 8) {
            createBtSignalTable(db);
        }
        if (oldVersion < 9) {
            createRegisterProductsTable(db);
        }
        if (oldVersion < 10) {
            addColumnIfMissing(db, "register_products", "is_propane", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(db, "register_products", "lcr_node",   "INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 11) {
            addColumnIfMissing(db, "bt_signal", "mac",               "TEXT");
            addColumnIfMissing(db, "bt_signal", "rssi_quality",      "TEXT");
            addColumnIfMissing(db, "bt_signal", "source",            "TEXT");
            addColumnIfMissing(db, "bt_signal", "io_errors",         "INTEGER");
            addColumnIfMissing(db, "bt_signal", "io_timeouts",       "INTEGER");
            addColumnIfMissing(db, "bt_signal", "io_latency_avg_ms", "INTEGER");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_bt_signal_mac ON bt_signal(mac, ts_ms);");
        }
        if (oldVersion < 12) {
            createKnownTcpDeviceTable(db);
        }
        // v13: v_diagnostic_events (vue, aucune migration de données — DROP+CREATE est sans risque)
        if (oldVersion < 13) {
            createDiagnosticEventsView(db);
        }
        // v14: api_trace (nouvelle table, attempt_id nullable, sans FK stricte) + vue étendue en UNION
        if (oldVersion < 14) {
            createApiTraceTable(db);
            createDiagnosticEventsView(db);
        }
        // v15: diagnostic_rules (moteur de règles Phase 2) + seed des 4 premières règles
        if (oldVersion < 15) {
            createDiagnosticRulesTable(db);
            seedDiagnosticRules(db);
        }
        // v16: incident_history (boucle de rétroaction Phase 3)
        if (oldVersion < 16) {
            createIncidentHistoryTable(db);
        }
        // v17: log_bus_event (persistance LogBus complète — UI/API/IO_TX/IO_RX)
        if (oldVersion < 17) {
            createLogBusEventTable(db);
        }
        // v18: sync_watermark + diagnostic_match_history (préparation sync BD support centrale)
        if (oldVersion < 18) {
            createSyncWatermarkTable(db);
            createDiagnosticMatchHistoryTable(db);
        }
        // v19: 5e règle diagnostic (push Dataverse échoué) — appelée explicitement ici
        // car seedDiagnosticRules() ne se relance jamais sur une BD déjà seedée
        // (table non vide = skip, voir son garde en tête de méthode).
        if (oldVersion < 19) {
            seedDataversePushFailedRule(db);
        }
        // v20: v_diagnostic_events expose maintenant attempt_id (demande Paul, 3 août 2026 —
        // "afficher le processus lié" à un événement). DROP+CREATE d'une vue est toujours
        // sans risque de perte de données.
        if (oldVersion < 20) {
            createDiagnosticEventsView(db);
        }
        // v21 (demande Paul, 4 août 2026 — "ceci touche directement la couche support avec
        // le type de niveau nécessaire") : v_diagnostic_events expose maintenant AUSSI
        // log_bus_event en 3e branche UNION. Avant ce fix, log_bus_event persistait déjà
        // CHAQUE événement LogBus (dont [RSM-ABANDON] et les nouveaux LogBus.err() ajoutés
        // cette session), mais restait invisible en Support car v_diagnostic_events
        // n'incluait que delivery_event (ticket-scoped) et api_trace (attempt_id nullable,
        // mais toujours API only). Erreurs d'infrastructure pré-ticket (session/transport,
        // ex. getOrCreateLocked) n'avaient donc structurellement aucun endroit où vivre en
        // Support — pas un oubli isolé, une vraie lacune de conception. DROP+CREATE d'une
        // vue est toujours sans risque de perte de données.
        if (oldVersion < 21) {
            createDiagnosticEventsView(db);
        }
        // v22 (demande Paul, 6 août 2026 — "un log clair de la suppression d'un tab...
        // voir en clair l'accès à Dataverse qui échoue") : classification des niveaux
        // corrigée dans v_diagnostic_events — "[DATAVERSE-PUSH] ERR ticket=..." ne
        // matchait pas le pattern ERROR (qui exigeait "[ERR]" en tout début de message
        // littéralement), donc restait classé INFO comme n'importe quel message de
        // routine. "supprimé" (suppression de tab) ajouté aux patterns WARN pour rester
        // visible clairement plutôt que noyé. DROP+CREATE d'une vue est toujours sans
        // risque de perte de données.
        if (oldVersion < 22) {
            createDiagnosticEventsView(db);
        }
        // v23 (demande Paul, 7 août 2026 — "voir de manière évidente les connexions et
        // déconnexions") : niveaux CONNECT/DISCONNECT ajoutés à la classification, pour
        // un code couleur dédié côté UI, distinct des ERROR/WARN/INFO. DROP+CREATE d'une
        // vue est toujours sans risque de perte de données.
        if (oldVersion < 23) {
            createDiagnosticEventsView(db);
        }
        // v24 (demande Paul, 10 août 2026 — "grosse évidence que c'est un test") : niveau
        // TEST ajouté, priorité maximale dans la classification, pour un code couleur
        // dédié distinguant clairement un test manuel d'un vrai événement de livraison.
        if (oldVersion < 24) {
            createDiagnosticEventsView(db);
        }
        // v25 (demande Paul, 20 août 2026 — "on devra aussi ajouter le code FSM et
        // Produit_description FSM") — register_products captait déjà description (#11)
        // et is_propane (dérivé), mais jamais le code produit (#1) ni le type brut (#94)
        // eux-mêmes — seulement leur usage interne. Ajoutés ici pour affichage complet
        // dans la section Produit & Preset du tab. fsm_code/fsm_description ajoutés en
        // réservation pour plus tard (confirmé par Paul : "pour le moment... c'est pour
        // le futur") — colonnes présentes, jamais peuplées ni consultées pour l'instant.
        if (oldVersion < 25) {
            addColumnIfMissing(db, "register_products", "product_code",     "TEXT NOT NULL DEFAULT ''");
            addColumnIfMissing(db, "register_products", "product_type",    "INTEGER NOT NULL DEFAULT -1");
            addColumnIfMissing(db, "register_products", "fsm_code",        "TEXT");
            addColumnIfMissing(db, "register_products", "fsm_description", "TEXT");
        }
        // v26 (demande Paul, 17 sept 2026 — "j'ai une table registre dans
        // dataverse et localement, peux-tu me confirmer ça?") — nouvelle
        // table locale, miroir de filgo_registrecompteur, alimentée à
        // chaque validation de connexion réussie (INIT 1/7 REGISTRE).
        if (oldVersion < 26) {
            createRegistreTable(db);
        }
        // v27 (demande Paul, 17 sept 2026 — "c'est là qu'on récupère...
        // le firmware") — la validation ne se déclenche plus qu'à la
        // demande (Configurer → Démarrer la validation), plus
        // automatiquement à chaque connexion — et capture maintenant
        // aussi le firmware, déjà lu à cet endroit précis pour
        // l'affichage diagnostic mais jamais conservé jusqu'ici.
        if (oldVersion < 27) {
            addColumnIfMissing(db, "registre", "firmware", "TEXT");
        }
        // v28 (9 oct 2026, demande Paul) — stopid / productid (GUID Field
        // Service reçus par le deep link), transportés avec la livraison
        // courante exactement comme wo_id_guid. Aucune logique ne dépend
        // d'eux.
        if (oldVersion < 28) {
            addColumnIfMissing(db, "active_delivery", "stopid",    "TEXT");
            addColumnIfMissing(db, "active_delivery", "productid", "TEXT");
        }
        // v29 (29 oct 2026, demande Paul) — imprimantes par citerne (voir DB_VERSION).
        if (oldVersion < 29) {
            addColumnIfMissing(db, "registre", "citerne_guid", "TEXT");
            addColumnIfMissing(db, "registre", "citerne_nom",  "TEXT");
            createImprimanteCiterneTable(db);
        }
        // v30 : la cle unique passe de (citerne, format) a (citerne, cible). SQLite ne change pas une
        // contrainte UNIQUE en place : on recree la table et on recopie les lignes existantes.
        if (oldVersion < 30 && oldVersion >= 29) {
            db.execSQL("ALTER TABLE imprimante_citerne RENAME TO imprimante_citerne_v29");
            createImprimanteCiterneTable(db);
            db.execSQL("INSERT OR REPLACE INTO imprimante_citerne (truck_key, truck_id, format, company, driver_type, bt_mac, "
                + "printer_name, citerne_source, registre_serial, registre_nud, registre_guid, service_sync, service_msg, "
                + "service_ts_ms, dataverse_id, dataverse_version, ts_created_ms, ts_updated_ms) "
                + "SELECT truck_key, truck_id, format, company, driver_type, UPPER(COALESCE(bt_mac,'')), printer_name, "
                + "citerne_source, registre_serial, registre_nud, registre_guid, service_sync, service_msg, "
                + "service_ts_ms, dataverse_id, dataverse_version, ts_created_ms, ts_updated_ms FROM imprimante_citerne_v29");
            db.execSQL("DROP TABLE imprimante_citerne_v29");
        }
        // v31 : tables des formulaires et des bannieres d'impression (CREATE IF NOT EXISTS : sans risque a rejouer).
        if (oldVersion < 31) {
            createFormulaireImpressionTable(db);
            createBanniereImpressionTable(db);
        }
        // v32 (3 nov 2026, demande Paul) — type d'imprimante configuré dans le registre (champ LCP 56), lu à la validation.
        if (oldVersion < 32) {
            addColumnIfMissing(db, "registre", "type_imprimante", "INTEGER");
        }
        // v33 (9 nov 2026, demande Paul) — demandes de support envoyées (suivi du n° de ticket, flamme bleue).
        if (oldVersion < 33) {
            createDemandeSupportTable(db);
        }
        // v34 (10 nov 2026, demande Paul) — demande_support : champs de la livraison en colonnes + suivi de l'envoi à Dataverse.
        if (oldVersion < 34) {
            addColumnIfMissing(db, "demande_support", "tournee_id",    "TEXT");
            addColumnIfMissing(db, "demande_support", "stop_sequence", "INTEGER");
            addColumnIfMissing(db, "demande_support", "stop_type",     "TEXT");
            addColumnIfMissing(db, "demande_support", "stop_id",       "TEXT");
            addColumnIfMissing(db, "demande_support", "chauffeur",     "TEXT");
            addColumnIfMissing(db, "demande_support", "client",        "TEXT");
            addColumnIfMissing(db, "demande_support", "citerne_id",    "TEXT");
            addColumnIfMissing(db, "demande_support", "citerne_nom",   "TEXT");
            addColumnIfMissing(db, "demande_support", "wo_num",        "TEXT");
            addColumnIfMissing(db, "demande_support", "serie",         "TEXT");
            addColumnIfMissing(db, "demande_support", "node",          "INTEGER");
            addColumnIfMissing(db, "demande_support", "etat_registre", "TEXT");
            addColumnIfMissing(db, "demande_support", "erreur",        "TEXT");
            addColumnIfMissing(db, "demande_support", "tablette",      "TEXT");
            addColumnIfMissing(db, "demande_support", "lien_soti",     "TEXT");
            addColumnIfMissing(db, "demande_support", "nb_photos",     "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(db, "demande_support", "avec_video",    "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(db, "demande_support", "canal",         "TEXT");
            addColumnIfMissing(db, "demande_support", "envoye_dv",     "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(db, "demande_support", "maj_dv",        "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(db, "demande_support", "dv_id",         "TEXT");
        }
        // v35 (8 dec 2026, demande Paul) - en-tetes par unite organisationnelle (adresse, telephones, pied de page).
        if (oldVersion < 35) {
            createEnteteUniteTable(db);
        }
        // v36 (10 déc. 2026, demande Paul) — état du registre lu à la validation, à envoyer à Dataverse : compensation du
        // produit actif (#57/#58/#59), TicketRequired (#37) et dernière calibration (#91, texte brut).
        if (oldVersion < 36) {
            addColumnIfMissing(db, "registre", "compensation_type",  "INTEGER");
            addColumnIfMissing(db, "registre", "compensation_param", "REAL");
            addColumnIfMissing(db, "registre", "temp_base",          "REAL");
            addColumnIfMissing(db, "registre", "ticket_required",    "INTEGER");
            addColumnIfMissing(db, "registre", "calibration_registre", "TEXT");
        }
        if (oldVersion < 37) {
            DeeplinkHistoriqueStore.creerTable(db);
        }
    }

    // Demandes de support envoyées depuis l'écran simplifié. statut : ENVOYEE (en attente de la réponse du
    // support) puis REPONDUE (réponse reçue, ticket renseigné si reconnu). vu = 0 tant que le chauffeur n'a pas
    // rouvert l'écran de support (la flamme reste bleue jusque-là).
    private static void createDemandeSupportTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS demande_support (" +
            "id           INTEGER PRIMARY KEY AUTOINCREMENT," +
            "reference    TEXT    NOT NULL UNIQUE," +
            "sujet        TEXT," +
            "contexte     TEXT," +
            "commentaire  TEXT," +
            "avec_audio   INTEGER NOT NULL DEFAULT 0," +
            "teams_ok     INTEGER NOT NULL DEFAULT 0," +
            "envoye_le    INTEGER NOT NULL," +
            "statut       TEXT    NOT NULL DEFAULT 'ENVOYEE'," +
            "ticket       TEXT," +
            "repondu_le   INTEGER," +
            "vu           INTEGER NOT NULL DEFAULT 0," +
            "tournee_id   TEXT," +
            "stop_sequence INTEGER," +
            "stop_type    TEXT," +
            "stop_id      TEXT," +
            "chauffeur    TEXT," +
            "client       TEXT," +
            "citerne_id   TEXT," +
            "citerne_nom  TEXT," +
            "wo_num       TEXT," +
            "serie        TEXT," +
            "node         INTEGER," +
            "etat_registre TEXT," +
            "erreur       TEXT," +
            "tablette     TEXT," +
            "lien_soti    TEXT," +
            "nb_photos    INTEGER NOT NULL DEFAULT 0," +
            "avec_video   INTEGER NOT NULL DEFAULT 0," +
            "canal        TEXT," +                              // GRAPH (silencieux) | OUTLOOK (repli)
            "envoye_dv    INTEGER NOT NULL DEFAULT 0," +       // 1 = la ligne existe dans Dataverse
            "maj_dv       INTEGER NOT NULL DEFAULT 0," +       // 1 = modifiée ici depuis le dernier envoi à Dataverse
            "dv_id        TEXT)");
    }

    // =========================================================
    // LogBus event table (demande Paul, 31 juillet 2026 : "tout persister" — UI/API/IO_TX/IO_RX)
    //
    // LogBus (com.pa.lcr.lcp.log.LogBus) était jusqu'ici UN BUFFER 100% EN MÉMOIRE (5000
    // événements max, jamais persisté, jamais dans android.util.Log) — donc invisible pour
    // le RCA après coup, et absent du système de diagnostic (v_diagnostic_events). Cette
    // table le persiste réellement. Pas de FK vers delivery_attempt : LogBus est scopé par
    // "node" (registre), pas par ticket_no — un événement LogBus n'a pas de notion de ticket
    // au moment où il est émis (contrairement à delivery_event). Rotation par COUNT (voir
    // LogBusStore.pruneIfNeeded()) pour éviter la croissance illimitée vu le volume TX/RX.
    // =========================================================
    private static void createLogBusEventTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS log_bus_event (" +
            "id      INTEGER PRIMARY KEY AUTOINCREMENT," +
            "ts      INTEGER NOT NULL," +
            "node    INTEGER NOT NULL," +
            "src     TEXT NOT NULL," +   // UI/API/IO_TX/IO_RX (LogBus.Src.name())
            "msg     TEXT" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_log_bus_event_node_ts ON log_bus_event(node, ts);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_log_bus_event_ts ON log_bus_event(ts);");
    }

    // =========================================================
    // Sync watermark (demande Paul, 31 juillet 2026 — préparation sync BD support centrale)
    //
    // Marque le dernier id local synchronisé, PAR TABLE, vers Dataverse/BD support. Évite de
    // repousser les mêmes lignes chaque soir (sync incrémentale par delta, pas full-refresh).
    // table_name = nom de la table locale suivie (ex: 'delivery_event', 'log_bus_event').
    // =========================================================
    private static void createSyncWatermarkTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_watermark (" +
            "table_name      TEXT PRIMARY KEY," +
            "last_synced_id  INTEGER NOT NULL DEFAULT 0," +
            "updated_ts      INTEGER NOT NULL" +
            ");"
        );
    }

    // =========================================================
    // Diagnostic match history (demande Paul, 31 juillet 2026 — préparation agent IA)
    //
    // Persiste CHAQUE résultat de DiagnosticRuleEngine (jusqu'ici calculé à la volée et
    // jamais stocké — donc invisible pour calibrer les confidence ou pour un futur agent IA
    // qui analyserait la BD support centrale). rule_id nullable + pas de FK stricte : même
    // raisonnement que incident_history, un diagnostic peut en théorie être enregistré même
    // si la règle source a depuis été supprimée/modifiée.
    // =========================================================
    private static void createDiagnosticMatchHistoryTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS diagnostic_match_history (" +
            "id                  INTEGER PRIMARY KEY AUTOINCREMENT," +
            "ts                  INTEGER NOT NULL," +   // moment où le diagnostic a été évalué (pas celui de l'événement)
            "rule_id             INTEGER," +            // nullable, pas de FK stricte
            "rule_name           TEXT," +
            "ticket_no           TEXT," +
            "event_id            INTEGER," +            // event_id de v_diagnostic_events qui a matché
            "event_ts            INTEGER," +            // ts de cet événement (utile pour corréler dans le temps)
            "diagnostic          TEXT," +
            "confidence          INTEGER," +
            "support_level       TEXT," +
            "recommended_action  TEXT" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_match_hist_ticket ON diagnostic_match_history(ticket_no);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_match_hist_ts ON diagnostic_match_history(ts);");
    }

    // =========================================================
    // API trace table (Phase 1c — plan diagnostic intelligent, 27 juillet 2026)
    // attempt_id INTENTIONNELLEMENT nullable et SANS foreign key : delivery_event.attempt_id
    // est NOT NULL + FK stricte (foreign_keys=ON), donc les traces API qui arrivent hors
    // contexte d'une livraison (ex: avant qu'un delivery_attempt existe) ne peuvent pas y vivre.
    // =========================================================
    private static void createApiTraceTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS api_trace (" +
            "trace_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "ts INTEGER NOT NULL," +
            "method TEXT," +
            "path TEXT," +
            "status INTEGER," +
            "duration_ms INTEGER," +
            "serial_id TEXT," +      // best-effort, extrait du body JSON ou de la query string
            "ticket_no TEXT," +      // best-effort
            "attempt_id INTEGER," +  // nullable, pas de FK — best-effort seulement
            "detail_short TEXT" +
            ");"
        );
    }

    // =========================================================
    // Diagnostic rules engine (Phase 2 — plan diagnostic intelligent, 27 juillet 2026)
    //
    // ÉCART ASSUMÉ vs le schéma du plan original : deux colonnes ajoutées
    // (detail_like, data_json_like) qui n'étaient pas dans la proposition initiale.
    // Raison : les règles #4 (Queued timeout) et #7 (level=TRANSPORT) filtrent sur du
    // texte libre dans detail_short/data_json, pas sur event_code/event_type. Sans ces
    // colonnes, ces deux règles auraient dû être codées en dur dans DiagnosticRuleEngine
    // au lieu de vivre dans la table — ce qui aurait cassé l'objectif même d'avoir une
    // table de règles configurable (impossible d'ajouter une règle similaire plus tard
    // sans redéployer du code). À valider avec Paul si ce n'est pas le comportement voulu.
    // =========================================================
    private static void createDiagnosticRulesTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS diagnostic_rules (" +
            "rule_id            INTEGER PRIMARY KEY AUTOINCREMENT," +
            "name                TEXT NOT NULL," +
            "event_code          TEXT," +            // filtre principal (ex: 'ERR_MEDIA_NOT_READY')
            "event_type          TEXT," +             // filtre secondaire (ex: 'ALIGN_FAIL')
            "detail_like         TEXT," +             // pattern LIKE optionnel sur detail_short
            "data_json_like      TEXT," +             // pattern LIKE optionnel sur data_json
            "window_seconds      INTEGER DEFAULT 5," + // fenêtre de corrélation avec l'événement précédent
            "precondition_code   TEXT," +             // format 'TYPE=SOUS-CHAINE' (EXISTS) ou '!TYPE=SOUS-CHAINE' (NOT EXISTS)
            "diagnostic          TEXT NOT NULL," +
            "confidence          INTEGER NOT NULL," +  // 0-100, point de départ — à recalibrer via incident_history (Phase 3)
            "support_level       TEXT NOT NULL," +     // N1/N2/N3/N4
            "recommended_action  TEXT" +
            ");"
        );
    }

    private static void seedDiagnosticRules(SQLiteDatabase db) {
        // Ne seed que si la table est vide (idempotent — évite les doublons sur upgrade répété)
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM diagnostic_rules", null)) {
            if (c.moveToFirst() && c.getInt(0) > 0) return;
        } catch (Exception e) {
            Log.w(TAG, "seedDiagnosticRules: count check failed", e);
        }

        // Règle #1 — ALIGN_FAIL précédé (5s) d'un TAB_MEDIA_STATUS=OFF
        insertRule(db, "ALIGN_FAIL_MEDIA_OFF", null, "ALIGN_FAIL", null, null, 5,
                "TAB_MEDIA_STATUS=OFF",
                "Bluetooth/USB déconnecté pendant l'alignement",
                85, "N1", "Vérifier la connexion physique/appairage avant de relancer l'alignement");

        // Règle #4 — CONTINUE_RUN_FAIL avec 'Queued timeout' dans detail_short
        insertRule(db, "CONTINUE_RUN_FAIL_QUEUED_TIMEOUT", null, "CONTINUE_RUN_FAIL",
                "%Queued timeout%", null, 0, null,
                "Registre ne répond plus après CMD_RUN — perte de communication post-RUN",
                88, "N2", "Vérifier l'état du registre et relancer la livraison; escalader si récurrent");

        // Règle #5 — ERR_REGISTER_NOT_FOUND sans TAB_MEDIA_STATUS=READY dans les 30s précédentes
        insertRule(db, "REGISTER_NOT_FOUND_NO_READY", "ERR_REGISTER_NOT_FOUND", null, null, null, 30,
                "!TAB_MEDIA_STATUS=READY",
                "Registre jamais détecté sur ce transport — vérifier appairage/branchement physique",
                82, "N1", "Vérifier le branchement physique et l'appairage Bluetooth/USB");

        // Règle #7 — data_json contient level=TRANSPORT (tagErrorLevel(), déjà catégorisé dans le code)
        insertRule(db, "TRANSPORT_LEVEL_CONFIRMED", null, null, null, "%\"level\":\"TRANSPORT\"%", 0, null,
                "Exception de transport confirmée — pas une erreur logique applicative",
                90, "N1", "Vérifier la couche transport (BT/USB/TCP) plutôt que la logique métier");

        seedDataversePushFailedRule(db);
    }

    // =========================================================
    // Règle #8 — Push Dataverse échoué (ajouté 3 août 2026, suite ticket 10899/10900
    // introuvables dans filgo_lcr_delivery_statuses malgré résumé WO à jour). Matche sur
    // api_trace (via ApiTraceStore.addTraceAsync() dans LcrDeliverySync.pushPending()),
    // donc visible dans v_diagnostic_events (UNION api_trace) — contrairement à un simple
    // LogBus.api(), invisible au moteur de règles (log_bus_event n'est PAS dans la vue).
    // Extrait dans sa propre méthode (plutôt que seedDiagnosticRules()) pour pouvoir aussi
    // l'appeler depuis onUpgrade() sur les BD existantes déjà seedées (v18 et antérieures),
    // où seedDiagnosticRules() ne se relance jamais (table non vide = skip).
    // =========================================================
    private static void seedDataversePushFailedRule(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery(
                "SELECT COUNT(*) FROM diagnostic_rules WHERE name = ?",
                new String[]{"DATAVERSE_PUSH_FAILED"})) {
            if (c.moveToFirst() && c.getInt(0) > 0) return; // déjà présente — idempotent
        } catch (Exception e) {
            Log.w(TAG, "seedDataversePushFailedRule: count check failed", e);
            return;
        }

        insertRule(db, "DATAVERSE_PUSH_FAILED", "POST " + "filgo_lcr_delivery_statuses",
                "API_TRACE", "%push ERR%", null, 0, null,
                "Push Dataverse échoué — livraison restée en ERROR, ne sera PLUS retentée "
                    + "automatiquement (getPendingDeliveries() ne relit que les lignes PENDING)",
                90, "N3",
                "Vérifier le message d'erreur (réseau/MSAL/HTTP) dans le detail_short, "
                    + "puis relancer manuellement le push ou corriger getPendingDeliveries() "
                    + "pour inclure aussi les lignes ERROR");
    }

    private static void insertRule(SQLiteDatabase db, String name, String eventCode, String eventType,
                                    String detailLike, String dataJsonLike, int windowSeconds,
                                    String preconditionCode, String diagnostic, int confidence,
                                    String supportLevel, String recommendedAction) {
        android.content.ContentValues cv = new android.content.ContentValues();
        cv.put("name", name);
        cv.put("event_code", eventCode);
        cv.put("event_type", eventType);
        cv.put("detail_like", detailLike);
        cv.put("data_json_like", dataJsonLike);
        cv.put("window_seconds", windowSeconds);
        cv.put("precondition_code", preconditionCode);
        cv.put("diagnostic", diagnostic);
        cv.put("confidence", confidence);
        cv.put("support_level", supportLevel);
        cv.put("recommended_action", recommendedAction);
        db.insert("diagnostic_rules", null, cv);
    }

    // =========================================================
    // Incident history (Phase 3 — plan diagnostic intelligent, 27 juillet 2026)
    // rule_id nullable ET FK non contraignante en pratique (nullable != NOT NULL, donc
    // aucun conflit avec foreign_keys=ON — contrairement au cas delivery_event.attempt_id) :
    // un diagnostic manuel (sans règle automatique) peut donc être enregistré avec rule_id=NULL.
    // =========================================================
    private static void createIncidentHistoryTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS incident_history (" +
            "incident_id        INTEGER PRIMARY KEY AUTOINCREMENT," +
            "rule_id            INTEGER," +           // nullable — quelle règle a détecté ça (null si diagnostic manuel)
            "serial_id          TEXT," +
            "ticket_no          TEXT," +
            "symptom            TEXT NOT NULL," +
            "root_cause         TEXT," +
            "resolution         TEXT," +
            "resolution_time_ms INTEGER," +
            "validated_by       TEXT," +              // qui a confirmé (nom du dev/support)
            "occurrence_count   INTEGER DEFAULT 1," +
            "created_ts         INTEGER NOT NULL," +
            "FOREIGN KEY (rule_id) REFERENCES diagnostic_rules(rule_id)" +
            ");"
        );
    }


    private static void createDiagnosticEventsView(SQLiteDatabase db) {
        // DROP puis CREATE : une VIEW n'a pas d'état propre, donc pas de perte de données
        // possible en la recréant à chaque upgrade/onCreate. Garde onUpgrade idempotent.
        db.execSQL("DROP VIEW IF EXISTS v_diagnostic_events;");
        db.execSQL(
            "CREATE VIEW v_diagnostic_events AS " +
            "SELECT " +
            "  e.event_id, " +
            "  a.attempt_id, " +
            "  e.ts, " +
            "  a.serial_id, " +
            "  a.ticket_no, " +
            "  a.job_id, " +
            "  a.source            AS attempt_source, " +
            "  e.level, " +
            "  e.type               AS event_type, " +
            "  e.event_code, " +
            "  e.event_where, " +
            "  e.detail_short, " +
            "  e.data_json, " +
            "  s.last_state, " +
            "  s.result_json, " +
            "  s.error_json " +
            "FROM delivery_event e " +
            "JOIN delivery_attempt a ON a.attempt_id = e.attempt_id " +
            "LEFT JOIN delivery_summary s " +
            "  ON s.serial_id = a.serial_id AND s.ticket_no = a.ticket_no " +
            "UNION ALL " +
            "SELECT " +
            "  t.trace_id           AS event_id, " +
            "  NULL                 AS attempt_id, " +
            "  t.ts, " +
            "  t.serial_id, " +
            "  t.ticket_no, " +
            "  NULL                 AS job_id, " +
            "  'API_TRACE'           AS attempt_source, " +
            "  'INFO'                AS level, " +
            "  'API_TRACE'           AS event_type, " +
            "  (t.method || ' ' || t.path) AS event_code, " +
            "  'ApiServer'           AS event_where, " +
            "  (COALESCE(t.detail_short, '') || " +
            "   ' status=' || COALESCE(CAST(t.status AS TEXT), '?') || " +
            "   ' dur=' || COALESCE(CAST(t.duration_ms AS TEXT), '?') || 'ms') AS detail_short, " +
            "  NULL                 AS data_json, " +
            "  NULL                 AS last_state, " +
            "  NULL                 AS result_json, " +
            "  NULL                 AS error_json " +
            "FROM api_trace t " +
            "UNION ALL " +
            // ✅ v21 (demande Paul, 4 août 2026) — 3e branche : log_bus_event.
            // Couvre les erreurs d'infrastructure pré-ticket (session/transport,
            // ex. [RSM-ABANDON], opGetField80) qui n'ont ni attempt_id ni
            // ticket_no au moment où elles se produisent — seul le node est
            // connu. Niveau dérivé du contenu du message (LogBus n'a pas de
            // champ level natif) : ERROR si préfixé "[ERR]" (format exact de
            // LogBus.err()), WARN si le message signale une alerte/un abandon
            // explicite (⚠, ABANDON, BLOQUÉ, échoué/échec, supprimé), sinon INFO —
            // pour que la couche Support distingue vraiment les niveaux au
            // lieu de tout aplatir en INFO.
            //
            // ✅ FIX (6 août 2026, demande Paul — "je veux un log clair de la
            // suppression d'un tab... je veux aussi voir en clair l'accès à
            // Dataverse qui échoue") — le pattern ERROR ne matchait QUE les
            // messages commençant littéralement par "[ERR]" — ratant
            // complètement "[DATAVERSE-PUSH] ERR ticket=..." (le format réel
            // utilisé pour les échecs Dataverse), qui se retrouvait classé
            // INFO comme n'importe quel autre message de routine. Élargi
            // pour couvrir ce format, et "supprimé" (suppression de tab)
            // ajouté aux patterns WARN pour que ce soit visible clairement,
            // pas noyé dans le reste.
            "SELECT " +
            "  b.id                 AS event_id, " +
            "  NULL                 AS attempt_id, " +
            "  b.ts, " +
            "  NULL                 AS serial_id, " +
            "  NULL                 AS ticket_no, " +
            "  NULL                 AS job_id, " +
            "  'LOG_BUS'             AS attempt_source, " +
            "  CASE " +
            "    WHEN b.msg LIKE '%TEST-COMMUNICATION-MANUEL%' THEN 'TEST' " +
            "    WHEN b.msg LIKE '[ERR]%' OR b.msg LIKE '%] ERR %' OR b.msg LIKE '%ERR ticket=%' " +
            "         OR b.msg LIKE '%Unable to resolve host%' OR b.msg LIKE '%DATAVERSE-PUSH] ERR%' " +
            "         THEN 'ERROR' " +
            "    WHEN b.msg LIKE '%⚠%' OR b.msg LIKE '%ABANDON%' OR b.msg LIKE '%BLOQUÉ%' " +
            "         OR b.msg LIKE '%échoué%' OR b.msg LIKE '%échec%' OR b.msg LIKE '%supprimé%' THEN 'WARN' " +
            "    WHEN b.msg LIKE '[CONNEXION]%' THEN 'CONNECT' " +
            "    WHEN b.msg LIKE '[DÉCONNEXION]%' THEN 'DISCONNECT' " +
            "    ELSE 'INFO' " +
            "  END                  AS level, " +
            "  'LOG_BUS'             AS event_type, " +
            "  b.src                 AS event_code, " +
            "  ('LogBus(node=' || b.node || ')') AS event_where, " +
            "  b.msg                 AS detail_short, " +
            "  NULL                 AS data_json, " +
            "  NULL                 AS last_state, " +
            "  NULL                 AS result_json, " +
            "  NULL                 AS error_json " +
            "FROM log_bus_event b " +
            "ORDER BY ts;"
        );
    }

    // =========================================================
    // Table creation helpers
    // =========================================================
    private static void createDeliveryTables(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS delivery_summary (" +
            "serial_id TEXT NOT NULL," +
            "ticket_no TEXT NOT NULL," +
            "sale_no TEXT," +
            "last_state TEXT NOT NULL," +
            "last_source TEXT NOT NULL," +
            "last_job_id TEXT," +
            "first_ts INTEGER NOT NULL," +
            "last_ts INTEGER NOT NULL," +
            "result_json TEXT," +
            "error_json TEXT," +
            "start_ms INTEGER," +
            "end_ms INTEGER," +
            "start_utc TEXT," +
            "end_utc TEXT," +
            "duration_ms INTEGER," +
            "PRIMARY KEY (serial_id, ticket_no)" +
            ");"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS delivery_attempt (" +
            "attempt_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "serial_id TEXT NOT NULL," +
            "ticket_no TEXT NOT NULL," +
            "source TEXT NOT NULL," +
            "job_id TEXT," +
            "start_ts INTEGER NOT NULL," +
            "end_ts INTEGER," +
            "outcome TEXT," +
            "result_json TEXT," +
            "error_json TEXT," +
            "FOREIGN KEY (serial_id, ticket_no) " +
            "REFERENCES delivery_summary(serial_id, ticket_no) " +
            "ON DELETE CASCADE" +
            ");"
        );
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_attempt_lookup " +
            "ON delivery_attempt(serial_id, ticket_no, source, job_id);"
        );
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS delivery_event (" +
            "event_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "attempt_id INTEGER NOT NULL," +
            "ts INTEGER NOT NULL," +
            "level TEXT NOT NULL," +
            "type TEXT NOT NULL," +
            "message TEXT," +
            "data_json TEXT," +
            "event_level TEXT," +
            "event_code TEXT," +
            "event_where TEXT," +
            "detail_short TEXT," +
            "FOREIGN KEY (attempt_id) " +
            "REFERENCES delivery_attempt(attempt_id) " +
            "ON DELETE CASCADE" +
            ");"
        );
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_event_attempt_ts " +
            "ON delivery_event(attempt_id, ts);"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_level_ts ON delivery_event(event_level, ts);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_code_ts ON delivery_event(event_code, ts);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_summary_time ON delivery_summary(start_ms, end_ms);");
    }

    private static void createMediaTables(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS media_profile (" +
            "media_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "media_type TEXT NOT NULL," +
            "display_name TEXT," +
            "enabled INTEGER NOT NULL DEFAULT 1," +
            "is_active INTEGER NOT NULL DEFAULT 0," +
            "status TEXT NOT NULL DEFAULT 'DISCONNECTED'," +
            "last_error TEXT," +
            "created_ts INTEGER NOT NULL," +
            "last_seen_ts INTEGER," +
            "last_ok_ts INTEGER," +
            "usb_vid INTEGER," +
            "usb_pid INTEGER," +
            "usb_device_name TEXT," +
            "usb_permission INTEGER," +
            "serial_baud INTEGER," +
            "serial_data_bits INTEGER," +
            "serial_stop_bits INTEGER," +
            "serial_parity TEXT," +
            "serial_flow_control TEXT," +
            "bt_name TEXT," +
            "bt_mac TEXT," +
            "bt_uuid TEXT," +
            "bt_bond_state TEXT," +
            "bt_socket_state TEXT" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_active ON media_profile(is_active);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_type ON media_profile(media_type);");
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS media_event (" +
            "event_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "ts INTEGER NOT NULL," +
            "media_id INTEGER," +
            "media_type TEXT," +
            "level TEXT NOT NULL," +
            "code TEXT," +
            "message TEXT," +
            "data_json TEXT" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_event_ts ON media_event(ts);");
    }

    // =========================================================
    // Truck profile tables (v5)
    // =========================================================
    private static void createTruckTables(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS truck_profile (" +
            "truck_id TEXT PRIMARY KEY," +
            "bt_mac TEXT," +
            "bt_name TEXT," +
            "lcrnode_dec INTEGER," +
            "serial_id TEXT," +
            "default_product INTEGER," +
            "compartments TEXT," +
            "notes TEXT," +
            "active INTEGER NOT NULL DEFAULT 0," +
            "ts_created_ms INTEGER NOT NULL," +
            "ts_updated_ms INTEGER NOT NULL" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_truck_active ON truck_profile(active);");
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS truck_drift (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "truck_id TEXT NOT NULL," +
            "field_name TEXT NOT NULL," +
            "expected_value TEXT," +
            "actual_value TEXT," +
            "delivery_uid TEXT," +
            "acknowledged INTEGER NOT NULL DEFAULT 0," +
            "ts_ms INTEGER NOT NULL" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_drift_truck ON truck_drift(truck_id, ts_ms);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_drift_ack ON truck_drift(acknowledged);");
    }

    // =========================================================
    // Active delivery table (v6)
    // Une seule ligne (id=1) — livraison courante en cours.
    // Effacée à onDeliveryEnded. Permet de reprendre le poll
    // si l'APK est relancé pendant une livraison active.
    // =========================================================
    private static void createActiveDeliveryTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS active_delivery (" +
            "id INTEGER PRIMARY KEY CHECK (id = 1)," +
            "wo_num TEXT," +
            "wo_id_guid TEXT," +
            "job_id TEXT," +
            "mac TEXT," +
            "node INTEGER," +
            "serial_id TEXT," +
            "produit INTEGER," +
            "preset REAL," +
            "status TEXT," +
            "ts_started_ms INTEGER," +
            "stopid TEXT," +
            "productid TEXT" +
            ");"
        );
    }

    // =========================================================
    // BT Signal table (v8) — historique signal BT par transport
    // =========================================================
    private static void createBtSignalTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS bt_signal (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "transport_key TEXT NOT NULL," +
            "mac TEXT," +
            "ts_ms INTEGER NOT NULL," +
            "delivery_active INTEGER NOT NULL DEFAULT 0," +
            "source TEXT," +
            "rssi INTEGER," +
            "rssi_quality TEXT," +
            "io_samples INTEGER," +
            "io_score TEXT," +
            "io_errors INTEGER," +
            "io_timeouts INTEGER," +
            "io_latency_avg_ms INTEGER," +
            "notes TEXT" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bt_signal_ts ON bt_signal(transport_key, ts_ms);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bt_signal_mac ON bt_signal(mac, ts_ms);");
    }

    /**
     * ✅ AJOUTÉ (17 sept 2026, demande Paul) — registre : table locale
     * miroir de filgo_registrecompteur dans Dataverse. Clé métier =
     * numero_de_serie (même valeur que filgo_numerodeserie côté
     * Dataverse), pas le GUID Dataverse — l'app ne connaît le GUID
     * qu'une fois la fiche déjà trouvée/créée là-bas.
     * dataverse_version conserve le versionnumber lu à la dernière
     * synchronisation, pour détecter un changement concurrent avant
     * d'écraser une fiche déjà modifiée côté Dataverse (ex. par
     * Jacques) — voir RegistreStore pour la logique de comparaison.
     */
    private static void createRegistreTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS registre (" +
            "numero_de_serie          TEXT    NOT NULL PRIMARY KEY," +
            "registrecompteur_id      TEXT," +          // GUID Dataverse, une fois connu
            "nom                      TEXT," +          // filgo_registrecompteur1
            "nud                      INTEGER NOT NULL DEFAULT 0," + // filgo_nud (node)
            "adresse_bluetooth        TEXT," +
            "nom_bluetooth            TEXT," +
            "adresse_ip               TEXT," +
            "port_ip                  INTEGER," +
            "transport_prefere        INTEGER," +
            "type_dappareil           INTEGER," +
            "vitesse_de_communication INTEGER," +
            "coefficient_brut_net     REAL," +
            "date_de_calibration      TEXT," +
            "date_de_descellement     TEXT," +
            "numero_de_scelle         TEXT," +
            "identifiant_unite_lc3    TEXT," +
            "firmware                 TEXT," +          // lu uniquement lors de la validation manuelle (Configurer → Démarrer la validation)
            "type_imprimante          INTEGER," +       // v32 : champ LCP 56 (0..6), lu à la validation manuelle
            "compensation_type        INTEGER," +       // v36 : champ LCP 57 (produit actif)
            "compensation_param       REAL," +          // v36 : champ LCP 58
            "temp_base                REAL," +          // v36 : champ LCP 59
            "ticket_required          INTEGER," +       // v36 : champ LCP 37 (0/1 obligatoire, 2 jamais)
            "calibration_registre     TEXT," +          // v36 : champ LCP 91, texte brut
            "citerne_guid             TEXT," +          // v29 : filgo_actifciterne (GUID), lu dans Dataverse
            "citerne_nom              TEXT," +          // v29 : libellé de la citerne (valeur formatée de la recherche)
            "dataverse_version        TEXT," +          // dernier versionnumber connu, pour éviter d'écraser un changement concurrent
            "sync_status              TEXT    NOT NULL DEFAULT 'PENDING'," +
            "updated_at               INTEGER NOT NULL DEFAULT 0" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_registre_sync ON registre(sync_status);");
    }

    // Une ligne par (citerne, cible) : autant d'imprimantes Bluetooth que voulu, une seule HTTP (REGISTRE).
    // Le format est déduit du pilote (voir PrinterCatalog). truck_key = identifiant de la citerne en
    // majuscules (clé, insensible à la casse) ; truck_id garde la saisie d'origine.
    private static void createImprimanteCiterneTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS imprimante_citerne (" +
            "id               INTEGER PRIMARY KEY AUTOINCREMENT," +
            "truck_key        TEXT    NOT NULL," +
            "truck_id         TEXT    NOT NULL," +
            "format           TEXT    NOT NULL," +          // GRAND | PETIT (déduit du pilote)
            "company          TEXT," +                      // TEG_PROPANE | TEG_PETROLE | AUTRE | vide
            "driver_type      TEXT    NOT NULL," +          // nom d'enum du service d'impression
            "bt_mac           TEXT    NOT NULL DEFAULT ''," + // cible : MAC Bluetooth (majuscules), IP ou 127.0.0.1
            "printer_name     TEXT," +
            "citerne_source   TEXT    NOT NULL DEFAULT 'MANUEL'," + // DATAVERSE | MANUEL
            "registre_serial  TEXT," +
            "registre_nud     INTEGER," +
            "registre_guid    TEXT," +                      // registrecompteur_id Dataverse
            "service_sync     TEXT    NOT NULL DEFAULT 'PENDING'," + // PENDING | SENT | ERROR
            "service_msg      TEXT," +
            "service_ts_ms    INTEGER NOT NULL DEFAULT 0," +
            "dataverse_id     TEXT," +                      // réservé : futur push filgo_print_printers
            "dataverse_version TEXT," +
            "ts_created_ms    INTEGER NOT NULL," +
            "ts_updated_ms    INTEGER NOT NULL," +
            "UNIQUE(truck_key, bt_mac)" +
            ");"
        );
    }

    // Formulaires d'impression : meme structure que filgo_print_forms (Dataverse). code = filgo_code en minuscules.
    // Le PDF est dans la BD (BLOB) pour etre sauvegarde avec elle ; absent pour le format REGISTRE (texte).
    private static void createFormulaireImpressionTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS formulaire_impression (" +
            "code             TEXT    PRIMARY KEY," +
            "name             TEXT," +
            "format           TEXT    NOT NULL," +          // GRAND | PETIT | REGISTRE
            "version          TEXT," +                      // filgo_version
            "active           INTEGER NOT NULL DEFAULT 1," +
            "pdf              BLOB," +
            "pdf_sha256       TEXT," +
            "manifest         TEXT," +                      // tableau JSON des champs (filgo_manifest)
            "dataverse_id     TEXT," +
            "dataverse_modified TEXT," +                    // modifiedon : changement detecte par egalite, jamais par l'horloge
            "service_sync     TEXT    NOT NULL DEFAULT 'PENDING'," + // PENDING | SENT | ERROR
            "service_msg      TEXT," +
            "service_ts_ms    INTEGER NOT NULL DEFAULT 0," +
            "ts_updated_ms    INTEGER NOT NULL" +
            ");"
        );
    }

    // Bannieres d'impression : meme structure que filgo_print_banners (Dataverse). Lues et gardees ; pas encore
    // envoyees au service (il n'a pas encore de route pour elles).
    private static void createBanniereImpressionTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS banniere_impression (" +
            "code             TEXT    PRIMARY KEY," +
            "name             TEXT," +
            "logo             BLOB," +
            "logo_sha256      TEXT," +
            "address_line1    TEXT," +
            "city             TEXT," +
            "province         TEXT," +
            "postal_code      TEXT," +
            "phone            TEXT," +
            "tollfree_phone   TEXT," +
            "tax_info         TEXT," +
            "footer_text      TEXT," +
            "company          TEXT," +
            "version          TEXT," +
            "active           INTEGER NOT NULL DEFAULT 1," +
            "dataverse_id     TEXT," +
            "dataverse_modified TEXT," +
            "ts_updated_ms    INTEGER NOT NULL" +
            ");"
        );
    }

    // En-tetes par unite organisationnelle (msdyn_organizationalunit) : adresse, telephones, pied de page. 8 dec 2026.
    private static void createEnteteUniteTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS entete_unite (" +
            "code             TEXT    PRIMARY KEY," +
            "name             TEXT," +
            "address_line1    TEXT," +
            "city             TEXT," +
            "province         TEXT," +
            "postal_code      TEXT," +
            "phone            TEXT," +
            "tollfree_phone   TEXT," +
            "footer_line1     TEXT," +
            "footer_line2     TEXT," +
            "code_pa          TEXT," +
            "reference_erp    TEXT," +
            "map_key          TEXT," +
            "active           INTEGER NOT NULL DEFAULT 1," +
            "dataverse_id     TEXT," +
            "dataverse_modified TEXT," +
            "ts_updated_ms    INTEGER NOT NULL" +
            ");"
        );
    }

    private static void createRegisterProductsTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS register_products (" +
            "serial_id       TEXT    NOT NULL," +
            "note_idx        INTEGER NOT NULL," +
            "description     TEXT    NOT NULL DEFAULT ''," +
            "lcr_node        INTEGER NOT NULL DEFAULT 0," +
            "is_propane      INTEGER NOT NULL DEFAULT 0," +
            "updated_at      INTEGER NOT NULL DEFAULT 0," +
            "sync_status     TEXT    NOT NULL DEFAULT 'PENDING'," +
            // ✅ AJOUTÉ v25 (20 août 2026) — voir onUpgrade() pour le détail.
            "product_code    TEXT    NOT NULL DEFAULT ''," +
            "product_type    INTEGER NOT NULL DEFAULT -1," +
            "fsm_code        TEXT," +
            "fsm_description TEXT," +
            "PRIMARY KEY (serial_id, note_idx)" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rp_sync ON register_products(sync_status);");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rp_serial_desc ON register_products(serial_id, description);");
    }

    /**
     * ✅ known_tcp_device — équivalent "appareils appairés" pour raw TCP (N-Port).
     * Contrairement au Bluetooth, il n'existe aucun appairage niveau OS pour un
     * N-Port : cette table est la mémoire locale de l'APK, alimentée à chaque
     * connexion TCP réussie (manuelle ou via scan subnet), pour éviter de
     * retaper l'IP à chaque livraison.
     */
    private static void createKnownTcpDeviceTable(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS known_tcp_device (" +
            "ip           TEXT    NOT NULL," +
            "port         INTEGER NOT NULL," +
            "label        TEXT    NOT NULL DEFAULT ''," +
            "serial_id    TEXT," +
            "lcr_node     INTEGER," +
            "last_ok_ms   INTEGER NOT NULL DEFAULT 0," +
            "created_ms   INTEGER NOT NULL DEFAULT 0," +
            "PRIMARY KEY (ip, port)" +
            ");"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ktd_last_ok ON known_tcp_device(last_ok_ms DESC);");
    }

    // =========================================================
    // Column helper
    // =========================================================
    private static void addColumnIfMissing(SQLiteDatabase db, String table, String col, String type) {
        boolean exists = false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            int nameIdx = c.getColumnIndex("name");
            while (c.moveToNext()) {
                String n = c.getString(nameIdx);
                if (col.equalsIgnoreCase(n)) {
                    exists = true;
                    break;
                }
            }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + col + " " + type);
        }
    }
}
