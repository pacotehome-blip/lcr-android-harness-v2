package com.pa.lcrdemo.auth;

import android.app.Activity;
import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import com.microsoft.identity.client.AcquireTokenParameters;
import com.microsoft.identity.client.AcquireTokenSilentParameters;
import com.microsoft.identity.client.AuthenticationCallback;
import com.microsoft.identity.client.IAccount;
import com.microsoft.identity.client.IAuthenticationResult;
import com.microsoft.identity.client.ISingleAccountPublicClientApplication;
import com.microsoft.identity.client.PublicClientApplication;
import com.microsoft.identity.client.SilentAuthenticationCallback;
import com.microsoft.identity.client.exception.MsalException;
import com.microsoft.identity.client.exception.MsalUiRequiredException;
import com.pa.lcrdemo.R;
import java.util.Arrays;

/**
 * MsalTokenProvider — Fournit des tokens OAuth pour Dataverse.
 *
 * Pattern recommandé Microsoft :
 *  1) acquireTokenSilent d'abord
 *  2) acquireToken interactif si UI requise (premier login ou token expiré)
 *
 * Chemin : app/src/main/java/com/pa/lcrdemo/auth/MsalTokenProvider.java
 */
public class MsalTokenProvider {

    private static final String TAG = "MsalTokenProvider";

    // ✅ (fix 31 juillet 2026, demande Paul : "il ne doit JAMAIS concurrencer aucun
    // processus") — verrou global partagé par TOUTE l'app. Chaque `new MsalTokenProvider(...)`
    // crée une instance MSAL distincte (createSingleAccountPublicClientApplication), et en
    // mode Single Account, plusieurs instances actives en même temps peuvent se disputer le
    // même cache de compte/token sous-jacent.
    //
    // ✅ (2e fix, même jour) — `Semaphore(1)`, PAS `ReentrantLock`. Certains appelants
    // (ex: DeepLinkHandler) acquièrent le token de façon ASYNCHRONE : `.acquire()` se fait
    // sur le thread appelant, mais le callback MSAL terminal (onSuccess/onError, via
    // acquireTokenSilentFromWorker) s'exécute sur un thread DIFFÉRENT — un ReentrantLock
    // aurait levé IllegalMonitorStateException puisqu'il exige que lock()/unlock() soient
    // appelés par le MÊME thread. Semaphore n'a pas cette contrainte : n'importe quel
    // thread peut relâcher un permis acquis par un autre.
    //
    // Tout appelant DOIT faire `MSAL_SERIAL_LOCK.acquire()` avant d'utiliser MSAL et
    // `MSAL_SERIAL_LOCK.release()` dès que le token est obtenu (ou l'échec confirmé) —
    // toujours garanti même en cas d'exception (try/finally, ou release() dans chaque
    // callback terminal pour les flux asynchrones).
    public static final java.util.concurrent.Semaphore MSAL_SERIAL_LOCK =
            new java.util.concurrent.Semaphore(1);

    // ✅ Scope Dataverse — accès via l'utilisateur connecté
    public static final String[] SCOPES = new String[]{
        "https://dev-filgo-sonic.crm3.dynamics.com/.default"
    };

    /**
     * 10 dec 2026 (demande Paul — un APK pour DEV / QA / PROD) : le scope Dataverse suit l'environnement courant
     * (LcrConfig). SCOPES ci-dessus reste le defaut DEV ; DEV donne exactement la meme valeur qu'avant.
     */
    private String[] scopesDataverse() {
        try {
            String s = com.pa.lcrdemo.config.LcrConfig.getDataverseScope(appContext);
            if (s != null && !s.trim().isEmpty()) return new String[]{s.trim()};
        } catch (Exception e) {
            Log.w(TAG, "scopesDataverse: config illisible — scope DEV par défaut: " + e.getMessage());
        }
        return SCOPES;
    }

    // ✅ Scopes Microsoft Graph (demande de support : courriel + message Teams). Délégués, silencieux
    // seulement : si le consentement n'est pas accordé dans Entra, l'appelant utilise son repli.
    public static final String[] GRAPH_SCOPES = new String[]{
        "https://graph.microsoft.com/Mail.Send",
        "https://graph.microsoft.com/ChatMessage.Send",
        // ✅ 10 nov 2026 (demande Paul) — nom + courriel du chauffeur connecté (GET /me) ajoutés au message de support.
        // User.Read est déjà accordé dans Entra (délégué).
        "https://graph.microsoft.com/User.Read"
    };

    /** Dépôt du journal et du message vocal dans OneDrive pour les joindre au message Teams — jeton demandé SÉPARÉMENT. */
    public static final String[] GRAPH_SCOPES_FICHIERS = new String[]{
        "https://graph.microsoft.com/Files.ReadWrite"
    };

    /** Lecture de la boîte de réception (n° de ticket de la réponse automatique) — jeton demandé SÉPARÉMENT. */
    public static final String[] GRAPH_SCOPES_LECTURE = new String[]{
        "https://graph.microsoft.com/Mail.Read"
    };

    private final Context appContext;
    private ISingleAccountPublicClientApplication msalApp;

    public MsalTokenProvider(Context context) {
        this.appContext = context.getApplicationContext();
    }

    // =========================================================
    // Init — créer l'instance MSAL
    // =========================================================

    public interface InitCallback {
        void onReady();
        void onError(Exception e);
    }

    public void init(@NonNull InitCallback callback) {
        PublicClientApplication.createSingleAccountPublicClientApplication(
            appContext,
            R.raw.auth_config,
            new PublicClientApplication.ISingleAccountApplicationCreatedListener() {
                @Override
                public void onCreated(ISingleAccountPublicClientApplication app) {
                    msalApp = app;
                    Log.i(TAG, "MSAL initialisé");
                    callback.onReady();
                }
                @Override
                public void onError(MsalException e) {
                    Log.e(TAG, "MSAL init ERR: " + e.getMessage());
                    callback.onError(e);
                }
            }
        );
    }

    // =========================================================
    // Acquérir un token — silent d'abord, interactif ensuite
    // =========================================================

    // ✅ Token silent depuis WorkManager (pas d Activity)
    public void acquireTokenSilentFromWorker(@NonNull TokenCallback callback) {
        if (msalApp == null) {
            callback.onError(new IllegalStateException("MSAL non initialisé"));
            return;
        }
        msalApp.getCurrentAccountAsync(
            new ISingleAccountPublicClientApplication.CurrentAccountCallback() {
                @Override
                public void onAccountLoaded(IAccount account) {
                    if (account == null) {
                        callback.onError(new RuntimeException("Aucun compte — login interactif requis"));
                        return;
                    }
                    acquireTokenSilent(account, null, callback);
                }
                @Override
                public void onAccountChanged(IAccount prior, IAccount current) {}
                @Override
                public void onError(MsalException e) {
                    callback.onError(e);
                }
            }
        );
    }

    // ✅ Token Microsoft Graph, SILENCIEUX seulement (jamais d'écran de connexion).
    public void acquireGraphTokenSilent(@NonNull final String[] scopes, @NonNull TokenCallback callback) {
        if (msalApp == null) {
            callback.onError(new IllegalStateException("MSAL non initialisé"));
            return;
        }
        msalApp.getCurrentAccountAsync(
            new ISingleAccountPublicClientApplication.CurrentAccountCallback() {
                @Override
                public void onAccountLoaded(IAccount account) {
                    if (account == null) {
                        callback.onError(new RuntimeException("Aucun compte connecté"));
                        return;
                    }
                    AcquireTokenSilentParameters params = new AcquireTokenSilentParameters.Builder()
                        .forAccount(account)
                        .fromAuthority(account.getAuthority())
                        .withScopes(Arrays.asList(scopes))
                        .withCallback(new SilentAuthenticationCallback() {
                            @Override public void onSuccess(IAuthenticationResult r) { callback.onSuccess(r.getAccessToken()); }
                            @Override public void onError(MsalException e) { callback.onError(e); }
                        })
                        .build();
                    msalApp.acquireTokenSilentAsync(params);
                }
                @Override public void onAccountChanged(IAccount prior, IAccount current) {}
                @Override public void onError(MsalException e) { callback.onError(e); }
            }
        );
    }

    public interface TokenCallback {
        void onSuccess(String accessToken);
        void onError(Exception e);
    }

    public void acquireToken(@NonNull Activity activity,
                             @NonNull TokenCallback callback) {
        if (msalApp == null) {
            callback.onError(new IllegalStateException("MSAL non initialisé — appeler init() d'abord"));
            return;
        }

        msalApp.getCurrentAccountAsync(
            new ISingleAccountPublicClientApplication.CurrentAccountCallback() {
                @Override
                public void onAccountLoaded(IAccount account) {
                    if (account == null) {
                        // Premier login — flow interactif
                        Log.i(TAG, "Aucun compte — login interactif");
                        acquireTokenInteractive(activity, callback);
                        return;
                    }
                    // Token silent
                    Log.i(TAG, "Compte trouvé — token silent");
                    acquireTokenSilent(account, activity, callback);
                }
                @Override
                public void onAccountChanged(IAccount prior, IAccount current) {
                    Log.w(TAG, "Compte changé");
                }
                @Override
                public void onError(MsalException e) {
                    Log.e(TAG, "getCurrentAccount ERR: " + e.getMessage());
                    acquireTokenInteractive(activity, callback);
                }
            }
        );
    }

    private void acquireTokenSilent(@NonNull IAccount account,
                                     @NonNull Activity activity,
                                     @NonNull TokenCallback callback) {
        AcquireTokenSilentParameters params = new AcquireTokenSilentParameters.Builder()
            .forAccount(account)
            .fromAuthority(account.getAuthority())
            .withScopes(Arrays.asList(scopesDataverse()))
            .withCallback(new SilentAuthenticationCallback() {
                @Override
                public void onSuccess(IAuthenticationResult result) {
                    Log.i(TAG, "Token silent OK");
                    callback.onSuccess(result.getAccessToken());
                }
                @Override
                public void onError(MsalException e) {
                    if (e instanceof MsalUiRequiredException) {
                        Log.i(TAG, "UI requise — login interactif");
                        acquireTokenInteractive(activity, callback);
                    } else {
                        Log.e(TAG, "Token silent ERR: " + e.getMessage());
                        callback.onError(e);
                    }
                }
            })
            .build();
        msalApp.acquireTokenSilentAsync(params);
    }

    private void acquireTokenInteractive(@NonNull Activity activity,
                                          @NonNull TokenCallback callback) {
        AcquireTokenParameters params = new AcquireTokenParameters.Builder()
            .startAuthorizationFromActivity(activity)
            .withScopes(Arrays.asList(scopesDataverse()))
            .withCallback(new AuthenticationCallback() {
                @Override
                public void onSuccess(IAuthenticationResult result) {
                    Log.i(TAG, "Token interactif OK");
                    callback.onSuccess(result.getAccessToken());
                }
                @Override
                public void onError(MsalException e) {
                    Log.e(TAG, "Token interactif ERR: " + e.getMessage());
                    callback.onError(e);
                }
                @Override
                public void onCancel() {
                    callback.onError(new RuntimeException("Login annulé"));
                }
            })
            .build();
        msalApp.acquireToken(params);
    }
}