package com.example.xmppserver.data

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

class AccountStore(context: Context) {

    data class StoredAccount(
        val username: String,
        val saltBase64: String,
        val hashBase64: String
    )

    private val prefs = context.getSharedPreferences("xmpp_accounts", Context.MODE_PRIVATE)
    private val accountGuard = Any()
    private val secureRandom = SecureRandom()
    private val sha256Digest = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }

    @Volatile
    private var cachedAccounts: LinkedHashMap<String, StoredAccount>? = null

    fun listUsernames(): List<String> {
        return synchronized(accountGuard) { loadAccountsLocked().keys.sorted() }
    }

    fun addOrUpdateAccount(rawUsername: String, rawPassword: String): String {
        val username = normalizeUsername(rawUsername)
        val password = rawPassword.trim()
        require(username.isNotEmpty()) { "Username is required" }
        require(password.length >= 4) { "Password must be at least 4 chars" }

        val salt = ByteArray(16)
        secureRandom.nextBytes(salt)

        val hash = sha256(salt + password.toByteArray(StandardCharsets.UTF_8))
        val saltBase64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val hashBase64 = Base64.encodeToString(hash, Base64.NO_WRAP)

        synchronized(accountGuard) {
            val accounts = LinkedHashMap(loadAccountsLocked())
            accounts[username] = StoredAccount(username, saltBase64, hashBase64)
            writeAccountsLocked(accounts)
        }
        return username
    }

    fun deleteAccount(rawUsername: String): Boolean {
        val username = normalizeUsername(rawUsername)
        if (username.isEmpty()) return false

        return synchronized(accountGuard) {
            val accounts = LinkedHashMap(loadAccountsLocked())
            val removed = accounts.remove(username) != null
            if (removed) writeAccountsLocked(accounts)
            removed
        }
    }

    fun verifyCredentials(authUsername: String, rawPassword: String): Boolean {
        val username = normalizeUsername(authUsername)
        if (username.isEmpty()) return false
        val password = rawPassword.trim()
        if (password.isEmpty()) return false

        val account = synchronized(accountGuard) { loadAccountsLocked()[username] } ?: return false
        val salt = decodeBase64(account.saltBase64) ?: return false
        val storedHash = decodeBase64(account.hashBase64) ?: return false
        val computedHash = sha256(salt + password.toByteArray(StandardCharsets.UTF_8))
        return MessageDigest.isEqual(storedHash, computedHash)
    }

    private fun normalizeUsername(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.US)
        if (cleaned.isEmpty()) return ""

        val localPart = cleaned.substringBefore('@')
        return localPart.filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
    }

    private fun sha256(input: ByteArray): ByteArray {
        val digest = requireNotNull(sha256Digest.get())
        digest.reset()
        return digest.digest(input)
    }

    private fun decodeBase64(raw: String): ByteArray? {
        return try {
            Base64.decode(raw, Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun loadAccountsLocked(): LinkedHashMap<String, StoredAccount> {
        cachedAccounts?.let { return it }
        val loaded = readAccountsFromPrefs()
        cachedAccounts = loaded
        return loaded
    }

    private fun readAccountsFromPrefs(): LinkedHashMap<String, StoredAccount> {
        val raw = prefs.getString(KEY_ACCOUNTS_JSON, "{}").orEmpty()
        val result = LinkedHashMap<String, StoredAccount>()
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }

        val keys = root.keys()
        while (keys.hasNext()) {
            val username = keys.next()
            val obj = root.optJSONObject(username) ?: continue
            val salt = obj.optString("salt", "")
            val hash = obj.optString("hash", "")
            if (salt.isNotEmpty() && hash.isNotEmpty()) {
                result[username] = StoredAccount(username, salt, hash)
            }
        }
        return result
    }

    private fun writeAccountsLocked(accounts: LinkedHashMap<String, StoredAccount>) {
        val root = JSONObject()
        for ((username, account) in accounts) {
            val obj = JSONObject()
            obj.put("salt", account.saltBase64)
            obj.put("hash", account.hashBase64)
            root.put(username, obj)
        }
        prefs.edit().putString(KEY_ACCOUNTS_JSON, root.toString()).apply()
        cachedAccounts = accounts
    }

    companion object {
        private const val KEY_ACCOUNTS_JSON = "accounts_v1"
    }
}
