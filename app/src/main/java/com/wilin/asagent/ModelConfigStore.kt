package com.wilin.asagent

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

data class ModelConfig(val provider: String, val model: String, val endpoint: String, val apiKey: String)

class ModelConfigStore(context: Context) : SQLiteOpenHelper(context, "model_config.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE configs(provider TEXT PRIMARY KEY, model TEXT NOT NULL, endpoint TEXT NOT NULL, nonce BLOB NOT NULL, secret BLOB NOT NULL)")
        db.execSQL("CREATE TABLE app_state(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("CREATE TABLE IF NOT EXISTS app_state(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    fun getActiveProvider(default: String): String {
        readableDatabase.rawQuery("SELECT value FROM app_state WHERE key='active_provider'", null).use { c ->
            return if (c.moveToFirst()) c.getString(0) else default
        }
    }

    fun setActiveProvider(provider: String) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO app_state(key,value) VALUES('active_provider',?)", arrayOf(provider))
    }

    fun save(config: ModelConfig) {
        require(CloudProviders.accepts(config.provider, config.endpoint)) { "服务商与接口不匹配" }
        val encrypted = encrypt(config.apiKey.toByteArray(Charsets.UTF_8))
        writableDatabase.execSQL("INSERT OR REPLACE INTO configs(provider,model,endpoint,nonce,secret) VALUES(?,?,?,?,?)",
            arrayOf(config.provider, config.model, config.endpoint, encrypted.first, encrypted.second))
        setActiveProvider(config.provider)
    }

    fun load(provider: String): ModelConfig? {
        readableDatabase.rawQuery("SELECT model,endpoint,nonce,secret FROM configs WHERE provider=?", arrayOf(provider)).use { c ->
            if (!c.moveToFirst()) return null
            val key = decrypt(c.getBlob(2), c.getBlob(3)).toString(Charsets.UTF_8)
            return ModelConfig(provider, c.getString(0), c.getString(1), key)
        }
    }

    private fun secretKey(): java.security.Key {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "asagent_model_config_key"
        if (!store.containsAlias(alias)) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generator.generateKey()
        }
        return store.getKey(alias, null)
    }

    private fun encrypt(input: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
        return cipher.iv to cipher.doFinal(input)
    }

    private fun decrypt(nonce: ByteArray, encrypted: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, nonce)); doFinal(encrypted) }
}
