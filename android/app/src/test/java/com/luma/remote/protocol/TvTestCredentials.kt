package com.luma.remote.protocol

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.*
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.*
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

internal class TvTestStore:TvSecrets {
    val data=ConcurrentHashMap<String,String>()
    override fun read(key:String)=data[key]
    override fun write(key:String,value:String) { data[key]=value }
    override fun remove(key:String) { data.remove(key) }
}
internal data class Tls(val cert:X509Certificate,val factory:SSLSocketFactory)
internal fun tls():Tls {
    val pair=KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val name=X500Name("CN=TV fixture")
    val signed=JcaX509v3CertificateBuilder(name,BigInteger.valueOf(System.nanoTime()),Date(System.currentTimeMillis()-1000),Date(System.currentTimeMillis()+86400000),name,pair.public).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
    val cert=JcaX509CertificateConverter().getCertificate(signed)
    val store=KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null);setKeyEntry("fixture",pair.private,"test".toCharArray(),arrayOf(cert)) }
    val km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store,"test".toCharArray()) }
    return Tls(cert,SSLContext.getInstance("TLS").apply { init(km.keyManagers,null,null) }.socketFactory)
}
