// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.hongguotv.core.PhoneSearchServer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

internal class TvInput {
    private data class Lease(val server: PhoneSearchServer,val result: JSONObject)
    private val leases = linkedMapOf<String,Lease>()

    @Synchronized fun open(kind: String, repeat: Boolean): JSONObject {
        val address = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress } ?: throw UiFailure("请先连接局域网")
        val id = UUID.randomUUID().toString()
        val result = JSONObject().put("session",id).put("state","waiting")
        val title = when(kind) { "search" -> "输入剧名"; "phone" -> "输入手机号"; else -> "输入数字" }
        val server = PhoneSearchServer(address.hostAddress!!, { value,_ ->
            synchronized(this) { result.put("state","completed").put("id",result.optInt("id")+1).put("value",value) }
        }, { synchronized(this) { leases.remove(id) } },pageTitle=title,pagePrompt=title,inputPlaceholder=title,repeatSearch=repeat)
        if(leases.size>=4) close(leases.keys.first())
        leases[id] = Lease(server,result)
        val bits = QRCodeWriter().encode(server.url,BarcodeFormat.QR_CODE,1,1)
        val svg = buildString {
            append("<svg xmlns='http://www.w3.org/2000/svg' width='512' height='512' viewBox='0 0 ${bits.width} ${bits.height}'><rect width='100%' height='100%' fill='white'/><path d='")
            for(y in 0 until bits.height) for(x in 0 until bits.width) if(bits[x,y]) append("M$x $y h1v1h-1z")
            append("'/></svg>")
        }
        return JSONObject(result.toString()).put("qr","data:image/svg+xml;base64,"+Base64.getEncoder().encodeToString(svg.toByteArray()))
    }

    @Synchronized fun poll(id: String) = leases[id]?.let { JSONObject(it.result.toString()) }
        ?: JSONObject().put("state","expired")

    @Synchronized fun close(id: String): JSONObject {
        leases.remove(id)?.server?.close()
        return JSONObject()
    }
}
