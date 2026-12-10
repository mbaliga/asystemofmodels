package xyz.mdhv.asom.desktop.win.jna

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import xyz.mdhv.asom.desktop.win.net.NetworkListPort
import xyz.mdhv.asom.desktop.win.net.NlmCategory
import xyz.mdhv.asom.desktop.win.net.NlmProfile
import xyz.mdhv.asom.desktop.win.net.NlmSignature

/**
 * The stored form of the Network List Manager: `HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\NetworkList\Profiles\{guid}` (ProfileName, Category) and
 * `...\Signatures\Unmanaged|Managed\<sig>` (ProfileGuid, DefaultGatewayMac). Read-only. A key or value that is missing is skipped, never defaulted. UNVERIFIED on a
 * real machine; the resolver treats a network it cannot place as UNKNOWN, which keeps the listener closed.
 */
class RegistryNetworkList : NetworkListPort {
    private val base = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\NetworkList"

    override fun profiles(): List<NlmProfile> {
        val root = "$base\\Profiles"
        if (!Advapi32Util.registryKeyExists(WinReg.HKEY_LOCAL_MACHINE, root)) return emptyList()
        return Advapi32Util.registryGetKeys(WinReg.HKEY_LOCAL_MACHINE, root).mapNotNull { k ->
            val p = "$root\\$k"
            val cat = if (Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE, p, "Category")) Advapi32Util.registryGetIntValue(WinReg.HKEY_LOCAL_MACHINE, p, "Category") else null
            val name = if (Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE, p, "ProfileName")) Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, p, "ProfileName") else ""
            NlmProfile(k, name, NlmCategory.ofRegistry(cat))
        }
    }

    override fun signatures(): List<NlmSignature> {
        val out = ArrayList<NlmSignature>()
        for (kind in listOf("Unmanaged", "Managed")) {
            val root = "$base\\Signatures\\$kind"
            if (!Advapi32Util.registryKeyExists(WinReg.HKEY_LOCAL_MACHINE, root)) continue
            for (k in Advapi32Util.registryGetKeys(WinReg.HKEY_LOCAL_MACHINE, root)) {
                val p = "$root\\$k"
                if (!Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE, p, "ProfileGuid")) continue
                val guid = Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, p, "ProfileGuid")
                val mac = if (Advapi32Util.registryValueExists(WinReg.HKEY_LOCAL_MACHINE, p, "DefaultGatewayMac")) {
                    Advapi32Util.registryGetBinaryValue(WinReg.HKEY_LOCAL_MACHINE, p, "DefaultGatewayMac").take(6).joinToString(":") { "%02x".format(it.toInt() and 0xff) }
                } else null
                out += NlmSignature(guid, mac)
            }
        }
        return out
    }
}
