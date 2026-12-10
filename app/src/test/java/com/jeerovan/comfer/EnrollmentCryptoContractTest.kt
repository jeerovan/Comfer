package com.jeerovan.comfer

import java.io.File
import java.security.GeneralSecurityException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EnrollmentCryptoContractTest {
    @Test fun flutterRecoveryRootAndSignaturesMatch() {
        val v = JSONObject(requireNotNull(javaClass.getResource("/enrollment-v1.json")).readText())
        val c = EnrollmentCrypto
        val list = File("src/main/assets/sync/bip39-english.txt").readLines()
        val account=v.getString("account"); val generation=v.getString("generation")
        val raw=c.decode(v.getString("entropy"),32)
        val phrase=c.words(raw,list)
        assertEquals(List(23){"abandon"}.plus("art").joinToString(" "),phrase)
        assertArrayEquals(raw,c.entropy(phrase,list))
        assertThrows(IllegalArgumentException::class.java) { c.entropy(List(24){"abandon"}.joinToString(" "),list) }
        val root=v.getJSONObject("root"); val owner=c.derive(raw,account,"ownership-sign")
        assertEquals(root.getString("ownershipPublicKey"),c.publicKey(owner))
        val proof=v.getJSONArray("proof")
        assertEquals(v.getString("signature"),c.sign(owner,c.tuple(*(0 until proof.length()).map { proof.get(it) }.toTypedArray())))
        val wrap=c.derive(raw,account,"recovery-wrap")
        val (master,identity)=c.unlock(account,generation,root,wrap)
        assertEquals(v.getString("master"),c.encode(master))
        assertEquals(v.getString("identity"),c.encode(identity))
        assertThrows(GeneralSecurityException::class.java) { c.unlock(account,account,root,wrap) }
        val newRoot=c.root(account,generation,c.publicKey(owner),wrap)
        val (newMaster,newIdentity)=c.unlock(account,generation,newRoot,wrap)
        assertArrayEquals(c.derive(newMaster,account,"logical-identity"),newIdentity)
    }
}
