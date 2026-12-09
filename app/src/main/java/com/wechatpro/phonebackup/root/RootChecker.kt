package com.wechatpro.phonebackup.root

import java.io.File

/** Root detection + shell execution. Keep all `su` calls behind this class. */
object RootChecker {
    fun isRootAvailable(): Boolean {
        if (File("/system/bin/su").exists() || File("/system/xbin/su").exists()) return true
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            p.waitFor() == 0 && p.inputStream.bufferedReader().readText().contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }
}

object RootShell {
    /** Run a command as root. Returns (exitCode, stdout, stderr). Never log the output blindly:
        it may contain paths, account names or database content. */
    fun run(command: String): Triple<Int, String, String> {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        return Triple(p.waitFor(), out, err)
    }
}
