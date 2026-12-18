package io.kodera.android.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.kodera.android.client.EncryptedFileTokenStore
import io.kodera.android.client.EncryptedMultiIssuerOidcStore
import io.kodera.android.client.OidcSessionStore
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.TokenStore
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Where the sealed session lives on this device. */
internal object SessionStorage {
    /**
     * Under filesDir. res/xml/data_extraction_rules.xml and res/xml/backup_rules.xml exclude this
     * directory, and each store below by name, from Auto Backup, cloud backup and device-to-device
     * transfer; SessionStorageTests parses both files against [BACKUP_EXCLUDED_STORES].
     */
    const val SESSION_DIRECTORY = "session"
    private const val SESSION_FILE = "core-session.bin"
    /** Per-issuer AES-256-GCM sealed OIDC grants (`<sha256(canonicalIssuer)>.bin`, AAD-bound). */
    const val OIDC_ISSUERS_DIRECTORY = "oidc-issuers"
    /** Non-authoritative sealed local space directory and active-issuer pointer (`F7`). */
    const val KNOWN_SPACES_FILE = "known-spaces.bin"
    /** The legacy `KDV1` vault of earlier versions, kept only until its one-time migration. */
    const val RUST_VAULT_FILE = "rust-vault.bin"
    /** The `KDV2` issuer entries: each issuer's `installation_id` and sealed Matrix sessions. */
    const val VAULT_V2_DIRECTORY = "vault-v2"
    const val VAULT_DEVICE_ID_FILE = "vault-device-id.txt"
    const val PUSH_DEVICE_ID_FILE = "push-device-id.txt"
    const val PUSH_STATE_FILE = "push-state.bin"
    const val PUSH_PROMPT_FILE = "push-prompt.txt"
    const val PUSH_CLEANUP_DIRECTORY = "push-cleanup"
    const val VAULT_UNWIPED_MARKER_FILE = "vault-unwiped.flag"
    const val SIGN_OUT_DIRECTORY = "sign-out-intents"
    private const val SIGN_OUT_KEY_ALIAS = "io.kodera.app.sign_out_intents"
    private const val PUSH_STATE_KEY_ALIAS = "io.kodera.app.push_state"
    private const val PUSH_CLEANUP_KEY_ALIAS = "io.kodera.app.push_cleanup"
    private const val KEY_ALIAS = "io.kodera.app.session"
    /** One Keystore key per canonical issuer SHA-256 hex digest. */
    const val OIDC_ISSUER_KEY_ALIAS_PREFIX = "io.kodera.app.oidc_issuer."
    private const val KNOWN_SPACES_KEY_ALIAS = "io.kodera.app.known_spaces"
    private const val RUST_VAULT_KEY_ALIAS = "io.kodera.app.rust_vault"
    /** One Keystore key per issuer entry: this prefix and the entry's file name. */
    const val VAULT_V2_KEY_ALIAS_PREFIX = "io.kodera.app.session_vault_v2."

    /**
     * Every store that holds a session, a vault key's ciphertext, an `installation_id` or a session
     * identifier, relative to filesDir. None may leave the device: each is excluded from backup and
     * transfer, and the Keystore keys that open them could not follow anyway.
     */
    val BACKUP_EXCLUDED_STORES: List<String> = listOf(
        SESSION_DIRECTORY,
        "$SESSION_DIRECTORY/$SIGN_OUT_DIRECTORY",
        "$SESSION_DIRECTORY/$SESSION_FILE",
        "$SESSION_DIRECTORY/$OIDC_ISSUERS_DIRECTORY",
        "$SESSION_DIRECTORY/$KNOWN_SPACES_FILE",
        "$SESSION_DIRECTORY/$RUST_VAULT_FILE",
        "$SESSION_DIRECTORY/$VAULT_V2_DIRECTORY",
        "$SESSION_DIRECTORY/$VAULT_DEVICE_ID_FILE",
        "$SESSION_DIRECTORY/$PUSH_DEVICE_ID_FILE",
        "$SESSION_DIRECTORY/$PUSH_STATE_FILE",
        "$SESSION_DIRECTORY/$PUSH_PROMPT_FILE",
        "$SESSION_DIRECTORY/$PUSH_CLEANUP_DIRECTORY",
        "$SESSION_DIRECTORY/$VAULT_UNWIPED_MARKER_FILE",
    )

    /** Directory under [filesDir] excluded from cloud backup and device-to-device transfer. */
    fun sessionDirectory(filesDir: File): File = File(filesDir, SESSION_DIRECTORY)

    /** The legacy sealed single-issuer session file under [filesDir]. */
    fun sessionFile(filesDir: File): File = File(sessionDirectory(filesDir), SESSION_FILE)

    /** Per-issuer sealed OIDC grant directory under [filesDir], excluded from backup and transfer. */
    fun oidcIssuersDirectory(filesDir: File): File = File(sessionDirectory(filesDir), OIDC_ISSUERS_DIRECTORY)

    /** Sealed non-authoritative local space directory under [filesDir], excluded from backup and transfer. */
    fun knownSpacesFile(filesDir: File): File = File(sessionDirectory(filesDir), KNOWN_SPACES_FILE)

    /** The legacy `KDV1` session vault file under [filesDir], excluded from cloud backup and transfer. */
    fun rustVaultFile(filesDir: File): File = File(sessionDirectory(filesDir), RUST_VAULT_FILE)

    /** The `KDV2` issuer entries under [filesDir], excluded from cloud backup and transfer. */
    fun vaultV2Directory(filesDir: File): File = File(sessionDirectory(filesDir), VAULT_V2_DIRECTORY)

    /** Local device identifier: the Matrix device ID, and the binding that authenticates a legacy `KDV1` item. */
    fun vaultDeviceIdFile(sessionDir: File): File = File(sessionDir, VAULT_DEVICE_ID_FILE)

    /** Registered payload-free push wakeup device identifier for explicit revocation on sign-out. */
    fun pushDeviceIdFile(sessionDir: File): File = File(sessionDir, PUSH_DEVICE_ID_FILE)

    /** Sealed per-device push registration state (UnifiedPush token binding & opaque room hints). */
    fun pushStateFile(filesDir: File): File = File(sessionDirectory(filesDir), PUSH_STATE_FILE)

    /** Persisted `POST_NOTIFICATIONS` refusal cooldown timestamp (`0600`, cleared on sign-out). */
    fun pushPromptFile(filesDir: File): File = File(sessionDirectory(filesDir), PUSH_PROMPT_FILE)

    /** Sealed durable pending push teardown records directory under [filesDir], excluded from backup. */
    fun pushCleanupDirectory(filesDir: File): File = File(sessionDirectory(filesDir), PUSH_CLEANUP_DIRECTORY)

    fun pushStateKeys(): SessionKeys = KeystoreSessionKeys(PUSH_STATE_KEY_ALIAS)
    fun pushCleanupKeys(): SessionKeys = KeystoreSessionKeys(PUSH_CLEANUP_KEY_ALIAS)

    fun pushStateStore(context: Context): io.kodera.android.push.PushStateStore =
        io.kodera.android.push.PushStateStore(pushStateFile(context.filesDir), pushStateKeys())

    fun pushPromptCooldownStore(context: Context): io.kodera.android.push.PushPromptCooldownStore =
        io.kodera.android.push.PushPromptCooldownStore(pushPromptFile(context.filesDir))

    fun pushCleanupStore(context: Context): io.kodera.android.client.PushCleanupStore =
        io.kodera.android.client.PushCleanupStore(
            directory = pushCleanupDirectory(context.filesDir),
            keys = pushCleanupKeys(),
            loopback = io.kodera.android.DevelopmentBuild.loopback,
        )

    /** Persistent refusal marker written if session vault destruction fails; blocks session restore until wiped. */
    fun unwipedMarkerFile(sessionDir: File): File = File(sessionDir, VAULT_UNWIPED_MARKER_FILE)

    fun signOutDirectory(filesDir: File): File = File(sessionDirectory(filesDir), SIGN_OUT_DIRECTORY)
    fun signOutKeys(): SessionKeys = KeystoreSessionKeys(SIGN_OUT_KEY_ALIAS)
    fun signOutIntents(context: Context, client: io.kodera.android.client.MatrixSessionExchangeClient) =
        io.kodera.android.client.SignOutIntentStore(signOutDirectory(context.filesDir), signOutKeys(), client,
            loopback = io.kodera.android.DevelopmentBuild.loopback)

    fun store(context: Context): TokenStore = EncryptedFileTokenStore(sessionFile(context.filesDir), KeystoreSessionKeys(KEY_ALIAS))

    /** The Keystore key of the per-issuer OIDC entry identified by [hashHex]. */
    fun oidcIssuerKeys(hashHex: String): SessionKeys = KeystoreSessionKeys(OIDC_ISSUER_KEY_ALIAS_PREFIX + hashHex)

    /** The Keystore key of the sealed non-authoritative local space directory. */
    fun knownSpacesKeys(): SessionKeys = KeystoreSessionKeys(KNOWN_SPACES_KEY_ALIAS)

    /** Multi-issuer sealed OIDC store under [context]'s filesDir with one-time legacy migration. */
    fun oidcSessionStore(context: Context): OidcSessionStore = oidcSessionStore(context.filesDir)

    fun oidcSessionStore(filesDir: File): EncryptedMultiIssuerOidcStore = EncryptedMultiIssuerOidcStore(
        oidcIssuersDirectory = oidcIssuersDirectory(filesDir),
        issuerKeys = ::oidcIssuerKeys,
        knownSpacesFile = knownSpacesFile(filesDir),
        knownSpacesKeys = knownSpacesKeys(),
        legacyFile = sessionFile(filesDir),
        legacyKeys = KeystoreSessionKeys(KEY_ALIAS),
        loopback = io.kodera.android.DevelopmentBuild.loopback,
    )

    fun rustVault(context: Context, intents: io.kodera.android.client.SignOutIntentStore? = null): RustSessionVault =
        rustVault(context.filesDir, intents)

    /** The `KDV2` vault under [filesDir]: every key it uses is a non-exportable Android Keystore key. */
    fun rustVault(filesDir: File, intents: io.kodera.android.client.SignOutIntentStore? = null): RustSessionVault = RustSessionVault(
        directory = vaultV2Directory(filesDir),
        issuerKeys = ::vaultV2Keys,
        legacyFile = rustVaultFile(filesDir),
        legacyKeys = legacyVaultKeys(),
        sealBeforeWipe = intents?.let { store -> { issuer, _, records ->
            for ((account, record) in records) store.seal(io.kodera.android.client.SignOutIntent(
                issuer, account.userId.removePrefix("@").removeSuffix(":${account.serverName}"),
                record.homeserverOrigin, account.serverName, accessToken = record.accessToken))
        } },
    )

    /** The Keystore key of the issuer entry named [name]. */
    fun vaultV2Keys(name: String): SessionKeys = KeystoreSessionKeys(VAULT_V2_KEY_ALIAS_PREFIX + name)

    /** The Keystore key of the legacy `KDV1` item. */
    fun legacyVaultKeys(): SessionKeys = KeystoreSessionKeys(RUST_VAULT_KEY_ALIAS)
}

/**
 * An AES-256-GCM key generated inside the Android Keystore: it never leaves it, cannot be exported,
 * and is not part of any backup. Usable after the first unlock, like the iOS Keychain item.
 */
internal class KeystoreSessionKeys(val alias: String) : SessionKeys {
    private val lock = Any()

    /** Nothing touches the Keystore until a key is first asked for. */
    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun existing(): SecretKey? = synchronized(lock) { keyStore().getKey(alias, null) as? SecretKey }

    override fun getOrCreate(): SecretKey = synchronized(lock) {
        (keyStore().getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    override fun destroy() {
        synchronized(lock) { keyStore().run { if (containsAlias(alias)) deleteEntry(alias) } }
    }

    companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}
