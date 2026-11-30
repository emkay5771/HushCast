package app.hushcast.automute.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HushCastPrefsWorkerModeTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
                val changed = removals + pending.keys
                listeners.toList().forEach { l ->
                    changed.forEach { k -> l.onSharedPreferenceChanged(this@InMemorySharedPreferences, k) }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }
    }

    private lateinit var prefs: InMemorySharedPreferences
    private lateinit var context: Context

    @Before
    fun setUp() {
        prefs = InMemorySharedPreferences()
        context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        HushCastPrefs.testEncryptOverride = { "enc:$it" }
        HushCastPrefs.testDecryptOverride = { it.removePrefix("enc:") }
    }

    @After
    fun tearDown() {
        HushCastPrefs.testEncryptOverride = null
        HushCastPrefs.testDecryptOverride = null
    }

    @Test
    fun `enabling the worker before its url is saved never selects HushCast Cloud`() {
        HushCastPrefs.setDesktopWorkerEnabled(context, true)
        assertEquals(WorkerMode.SELF_HOSTED, HushCastPrefs.getWorkerMode(context))

        HushCastPrefs.setDesktopWorkerUrl(context, "http://192.168.1.50:8765")
        assertEquals(WorkerMode.SELF_HOSTED, HushCastPrefs.getWorkerMode(context))
        assertTrue(HushCastPrefs.isWorkerActive(context))
        assertEquals("http://192.168.1.50:8765", HushCastPrefs.getDesktopWorkerUrl(context))
    }

    @Test
    fun `legacy desktop enabled with url migrates to SELF_HOSTED`() {
        prefs.edit()
            .putBoolean("desktop_worker_enabled", true)
            .putString("desktop_worker_url", "http://192.168.1.50:8765")
            .apply()

        assertEquals(WorkerMode.SELF_HOSTED, HushCastPrefs.getWorkerMode(context))
        assertTrue(HushCastPrefs.isWorkerActive(context))
        assertEquals("http://192.168.1.50:8765", HushCastPrefs.getDesktopWorkerUrl(context))
    }

    @Test
    fun `HUSHCAST_CLOUD resolves cloud url and jwt without overwriting BYO fields`() {
        HushCastPrefs.setSelfHostedWorkerUrl(context, "http://10.0.0.5:8765")
        HushCastPrefs.setSelfHostedWorkerToken(context, "byo-secret")
        HushCastPrefs.setCloudBaseUrl(context, "https://staging.hushcast.app/")
        HushCastPrefs.setCloudJwt(context, "cloud-jwt-abc", 1_900_000_000L)
        HushCastPrefs.setWorkerMode(context, WorkerMode.HUSHCAST_CLOUD)

        assertTrue(HushCastPrefs.isWorkerActive(context))
        assertEquals("https://staging.hushcast.app", HushCastPrefs.getDesktopWorkerUrl(context))
        assertEquals("cloud-jwt-abc", HushCastPrefs.getDesktopWorkerToken(context))

        HushCastPrefs.setWorkerMode(context, WorkerMode.SELF_HOSTED)
        assertEquals("http://10.0.0.5:8765", HushCastPrefs.getDesktopWorkerUrl(context))
        assertEquals("byo-secret", HushCastPrefs.getDesktopWorkerToken(context))
    }

    @Test
    fun `getDeviceId persists stable uuid and clearCloudAuth clears jwt`() {
        val id1 = HushCastPrefs.getDeviceId(context)
        val id2 = HushCastPrefs.getDeviceId(context)
        assertEquals(id1, id2)
        assertNotEquals("", id1)

        HushCastPrefs.setCloudJwt(context, "tok-1", 12345L)
        HushCastPrefs.setCachedEntitlementJson(context, """{"planId":"plus"}""")
        HushCastPrefs.clearCloudAuth(context)

        assertEquals("", HushCastPrefs.getCloudJwt(context))
        assertEquals(null, HushCastPrefs.getCachedEntitlementJson(context))
        assertFalse(HushCastPrefs.isWorkerActive(context))
    }
}
