package x.vladgba.files

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** APK install back ends besides the system installer screen: Shizuku, Dhizuku and root. */
object Installers {
    const val SYSTEM = 0
    const val SHIZUKU = 1
    const val DHIZUKU = 2
    const val ROOT = 3

    fun method(ctx: Context) = ctx.getSharedPreferences("pfiles", Context.MODE_PRIVATE).getInt("install_method", SYSTEM)
    fun setMethod(ctx: Context, m: Int) = ctx.getSharedPreferences("pfiles", Context.MODE_PRIVATE).edit().putInt("install_method", m).apply()

    /** Installs [f] with [method] on a worker thread and reports with a toast. */
    fun install(a: Activity, f: File, method: Int) {
        val ui = Handler(Looper.getMainLooper())
        Toast.makeText(a, R.string.installing, Toast.LENGTH_SHORT).show()
        Thread {
            val error: String? = try {
                when (method) {
                    SHIZUKU -> shizuku(f)
                    ROOT -> root(f)
                    DHIZUKU -> dhizuku(a, f)
                    else -> "unknown method"
                }
            } catch (e: Throwable) { e.message ?: e.javaClass.simpleName }
            ui.post {
                if (error == null) Toast.makeText(a, R.string.install_done, Toast.LENGTH_LONG).show()
                else Toast.makeText(a, a.getString(R.string.install_failed, error), Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun shizuku(f: File): String? {
        ShizukuFiles.awaitReady()
        if (!ShizukuFiles.available()) return "Shizuku is not connected"
        val out = ShizukuFiles.install(f) ?: return "Shizuku call failed"
        return if (out.contains("Success")) null else out.trim().ifEmpty { "failed" }
    }

    private fun root(f: File): String? {
        val p = ProcessBuilder("su", "-c", "pm install -r -S ${f.length()}").redirectErrorStream(true).start()
        FileInputStream(f).use { i -> p.outputStream.use { o -> i.copyTo(o, 64 * 1024) } }
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return if (out.contains("Success")) null else out.trim().ifEmpty { "failed" }
    }

    private fun dhizuku(a: Activity, f: File): String? {
        if (!Dhizuku.init(a)) return "Dhizuku is not running"
        if (!Dhizuku.isPermissionGranted()) {
            val latch = CountDownLatch(1)
            var granted = false
            Dhizuku.requestPermission(object : DhizukuRequestPermissionListener() {
                override fun onRequestPermission(grantResult: Int) {
                    granted = grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED
                    latch.countDown()
                }
            })
            latch.await(60, TimeUnit.SECONDS)
            if (!granted) return "Dhizuku permission denied"
        }
        if (Build.VERSION.SDK_INT >= 28) org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L")
        val (installer, ipi) = dhizukuInstaller(a)
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        val action = "${a.packageName}.INSTALL_RESULT.$id"
        val latch = CountDownLatch(1)
        var status = PackageInstaller.STATUS_FAILURE
        var message: String? = null
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                message = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @Suppress("DEPRECATION")
                    (i.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent)?.let {
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(it)
                    }
                } else latch.countDown()
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else a.registerReceiver(receiver, filter)
        try {
            openWrapped(ipi, id).use { s ->
                s.openWrite("base.apk", 0, f.length()).use { o: OutputStream ->
                    FileInputStream(f).use { it.copyTo(o, 64 * 1024) }
                    s.fsync(o)
                }
                val pi = PendingIntent.getBroadcast(a, id, Intent(action).setPackage(a.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                s.commit(pi.intentSender)
            }
            if (!latch.await(120, TimeUnit.SECONDS)) return "timed out"
        } finally {
            try { a.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
        return if (status == PackageInstaller.STATUS_SUCCESS) null else (message ?: "status $status")
    }

    /** Builds a PackageInstaller whose binder calls run with Dhizuku's device-owner identity. */
    private fun dhizukuInstaller(a: Context): Pair<PackageInstaller, Any> {
        val sm = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        val pmBinder = sm.invoke(null, "package") as IBinder
        val stub = Class.forName("android.content.pm.IPackageManager\$Stub")
        val ipm = stub.getMethod("asInterface", IBinder::class.java).invoke(null, Dhizuku.binderWrapper(pmBinder))
        val rawInstaller = ipm.javaClass.getMethod("getPackageInstaller").invoke(ipm)
        val rawBinder = rawInstaller!!.javaClass.getMethod("asBinder").invoke(rawInstaller) as IBinder
        val ipiStub = Class.forName("android.content.pm.IPackageInstaller\$Stub")
        val ipi = ipiStub.getMethod("asInterface", IBinder::class.java).invoke(null, Dhizuku.binderWrapper(rawBinder))
        val owner = Dhizuku.getOwnerComponent().packageName
        val userId = android.os.Process.myUserHandle().hashCode()
        val ctor = PackageInstaller::class.java.declaredConstructors.first { it.parameterTypes.firstOrNull()?.name == "android.content.pm.IPackageInstaller" }
        ctor.isAccessible = true
        val installer = (if (ctor.parameterTypes.size == 4) ctor.newInstance(ipi, owner, null, userId)
            else ctor.newInstance(ipi, owner, userId)) as PackageInstaller
        return installer to ipi!!
    }

    /** The session binder must be wrapped too, otherwise its calls run as this app and are refused. */
    private fun openWrapped(ipi: Any, id: Int): PackageInstaller.Session {
        val raw = ipi.javaClass.getMethod("openSession", Int::class.javaPrimitiveType).invoke(ipi, id)!!
        val rawBinder = raw.javaClass.getMethod("asBinder").invoke(raw) as IBinder
        val stub = Class.forName("android.content.pm.IPackageInstallerSession\$Stub")
        val wrapped = stub.getMethod("asInterface", IBinder::class.java).invoke(null, Dhizuku.binderWrapper(rawBinder))
        val ctor = PackageInstaller.Session::class.java.declaredConstructors.first { it.parameterTypes.size == 1 }
        ctor.isAccessible = true
        return ctor.newInstance(wrapped) as PackageInstaller.Session
    }
}
