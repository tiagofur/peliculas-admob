package mx.creapolis.peliculas.android.core.auth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.encodeToString
import mx.creapolis.peliculas.android.core.network.ApiClient

/**
 * Sesión cifrada con Keystore (equivalente Android del Llavero de iOS).
 * Si el archivo está corrupto, se empieza de cero: el usuario vuelve a entrar.
 */
class EncryptedSessionStorage(context: Context) : SessionStorage {

  private val prefs by lazy {
    runCatching {
      val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
      EncryptedSharedPreferences.create(
        context, "peliculas.session.v2", masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
      )
    }.getOrNull()
  }

  private var memoryFallback: StoredSession? = null

  override fun load(): StoredSession? {
    val p = prefs ?: return memoryFallback
    return p.getString(KEY, null)?.let { raw ->
      runCatching { ApiClient.decodeFromString<StoredSession>(raw) }.getOrNull()
    }
  }

  override fun save(session: StoredSession) {
    val p = prefs
    if (p == null) {
      memoryFallback = session
      return
    }
    p.edit().putString(KEY, ApiClient.encodeToString(session)).apply()
  }

  override fun clear() {
    memoryFallback = null
    prefs?.edit()?.remove(KEY)?.apply()
  }

  private companion object { const val KEY = "session" }
}
