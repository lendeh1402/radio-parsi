package ir.radioparsi.app

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Resolves stream, redirect and HLS segment hosts through encrypted DNS.
 * Uses literal bootstrap IPs so resolving the DNS providers does not require
 * the carrier's normal DNS resolver.
 */
object RadioDns {
    private val encryptedResolvers: List<Pair<String, DnsOverHttps>> by lazy {
        val googleClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val cloudflareClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()

        val google = DnsOverHttps.Builder()
            .client(googleClient)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)),
                InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4))
            )
            .build()

        val cloudflare = DnsOverHttps.Builder()
            .client(cloudflareClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
                InetAddress.getByAddress(byteArrayOf(1, 0, 0, 1))
            )
            .build()

        listOf("Google DoH" to google, "Cloudflare DoH" to cloudflare)
    }

    val resolver: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            var lastError: Exception? = null
            val reports = mutableListOf<String>()
            for ((name, dns) in encryptedResolvers) {
                try {
                    val addresses = dns.lookup(hostname)
                    if (addresses.isNotEmpty()) return addresses
                    reports += "$name: پاسخ خالی برای $hostname"
                } catch (error: Exception) {
                    lastError = error
                    val targetError = error.javaClass.simpleName + (error.message?.let { ": " + it.take(70) } ?: "")
                    val control = try {
                        dns.lookup("example.com")
                        "example.com=OK"
                    } catch (controlError: Exception) {
                        "example.com=${controlError.javaClass.simpleName}" +
                            (controlError.message?.let { ": " + it.take(55) } ?: "")
                    }
                    reports += "$name: $targetError؛ کنترل $control"
                }
            }
            throw UnknownHostException(
                "گزارش DoH برای $hostname: " +
                    reports.joinToString(" | ").take(300)
            ).also { if (lastError != null) it.initCause(lastError) }
        }
    }
}
