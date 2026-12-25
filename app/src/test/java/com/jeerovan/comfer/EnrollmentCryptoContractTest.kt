package com.jeerovan.comfer

import java.io.File
import java.security.GeneralSecurityException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EnrollmentCryptoContractTest {
    @Test fun replaceLostDeviceKeysKeepsHistoricalImagesAndIdentity() {
        val c = EnrollmentCrypto
        val scope = EnrollmentScope("subject", java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString(), null)
        val old = c.fresh()
        val identity = c.fresh()
        val wrap = c.fresh()
        val photo = c.sealPhoto(scope, byteArrayOf(2,3), old)
        val root = c.rotateRoot(scope.account,scope.generation,c.publicKey(c.fresh()),wrap,old,identity)
        val (ring,stable) = c.unlock(scope.account,scope.generation,root,wrap)
        val grant=JSONObject().put("epoch",1).put("master",c.encode(old)).put("identity",c.encode(identity))
        assertTrue(c.continues(grant,ring,stable))
        assertFalse(c.continues(grant,ring,c.fresh()))
        assertFalse(c.continues(grant,c.fresh()+c.fresh(),stable))
        assertFalse(c.continues(grant,old,identity))
        assertEquals(64,ring.size)
        assertArrayEquals(identity,stable)
        assertArrayEquals(old,ring.copyOfRange(0,32))
        fun read(snapshot:JSONObject,keys:ByteArray):ByteArray {
            val descriptor=snapshot.getJSONObject("descriptor")
            return c.openPhoto(scope,descriptor,c.decode(snapshot.getString("bytes"),descriptor.getInt("size")),keys)
        }
        assertArrayEquals(byteArrayOf(2,3),read(photo,ring))
        val fresh=c.sealPhoto(scope,byteArrayOf(5,7),ring)
        assertEquals(2,fresh.getJSONObject("descriptor").getJSONObject("key").getInt("keyEpoch"))
        assertThrows(IllegalArgumentException::class.java) { read(fresh,old) }
        assertArrayEquals(byteArrayOf(5,7),read(fresh,ring))
        assertThrows(GeneralSecurityException::class.java) { c.unlock(scope.account,scope.generation,root,c.fresh()) }
    }

    @Test fun flutterRotatedRootOpensHistoricalAndCurrentPhotos() {
        val data=JSONObject(requireNotNull(javaClass.getResource("/flutter-protection-v1.json")).readText())
        val c=EnrollmentCrypto
        val scope=EnrollmentScope("test",data.getString("account"),data.getString("generation"),null)
        val root=data.getJSONObject("root")
        val recovery=ByteArray(32){it.toByte()}
        val seed=c.derive(recovery,scope.account,"ownership-sign")
        assertEquals(c.publicKey(seed),root.getString("ownershipPublicKey"))
        val wrap=c.derive(recovery,scope.account,"recovery-wrap")
        val keys=c.unlock(scope.account,scope.generation,root,wrap)
        for ((name,epoch) in listOf("before" to 1,"after" to 2)) {
            val packet=data.getJSONObject(name)
            val descriptor=packet.getJSONObject("descriptor")
            assertEquals(epoch,descriptor.getJSONObject("key").getInt("keyEpoch"))
            val bytes=c.decode(packet.getString("bytes"),descriptor.getInt("size"))
            assertArrayEquals(byteArrayOf(4,epoch.toByte()),c.openPhoto(scope,descriptor,bytes,keys.first))
        }
    }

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
