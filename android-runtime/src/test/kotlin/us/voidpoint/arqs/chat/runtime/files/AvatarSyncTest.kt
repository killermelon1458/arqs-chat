package us.voidpoint.arqs.chat.runtime.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AvatarSyncTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node(features: List<String> = CHAT_FEATURES) = Node(network, features).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private fun picture(side: Int) = AvatarInput(
        ByteArrayOutputStream().also {
            Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray(),
    )

    private suspend fun settle(a: Node, b: Node) = repeat(4) {
        for ((from, to) in listOf(a to b, b to a)) {
            from.runtime.maintain()
            from.runtime.sync()
            to.runtime.sync()
        }
    }

    private fun Node.contactOf(peer: Node) = chat.installationDao().contact(contactId(peer))!!

    private fun Node.width(ref: String) =
        BitmapFactory.decodeFile(runtime.pictures.file(ref)!!.path).width

    @Test
    fun aChosenPictureArrivesShrunkNeverReplacesTheUsersChoiceAndCanBeRemoved() = runBlocking {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        settle(alice, bob)
        bob.runtime.pictures.setContact(bob.contactId(alice), picture(40))
        val chosen = bob.contactOf(alice).avatarRef

        alice.runtime.pictures.setOwn(picture(1000))
        settle(alice, bob)
        val received = bob.contactOf(alice)
        assertEquals(chosen, received.avatarRef)
        assertEquals(512, bob.width(received.receivedAvatarRef!!))
        assertEquals(1, received.receivedAvatarRevision)

        val sent = alice.submitted.size
        settle(alice, bob)
        assertEquals("nothing is sent twice", sent, alice.submitted.size)

        alice.runtime.pictures.setOwn(null)
        settle(alice, bob)
        assertNull(bob.contactOf(alice).receivedAvatarRef)
        assertEquals(2, bob.contactOf(alice).receivedAvatarRevision)
        assertEquals(chosen, bob.contactOf(alice).avatarRef)
    }

    @Test
    fun anOlderPictureWaitsForTheConfirmation() = runBlocking {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        alice.runtime.pictures.setOwn(picture(64))
        // As after an upgrade: a picture exists and was never offered for sharing.
        val dao = alice.chat.installationDao()
        dao.updateInstallation(dao.installation()!!.copy(shareAvatar = false, avatarRevision = 0))
        settle(alice, bob)
        assertNull(bob.contactOf(alice).receivedAvatarRef)

        alice.runtime.pictures.shareOwn()
        settle(alice, bob)
        assertNotNull(bob.contactOf(alice).receivedAvatarRef)
    }

    @Test
    fun aContactOnAnOlderBuildOrABlockedOneGetsOrKeepsNothing() = runBlocking {
        val alice = node()
        val old = node(listOf("file1"))
        connect(alice, old)
        alice.runtime.pictures.setOwn(picture(64))
        settle(alice, old)
        assertNull(old.contactOf(alice).receivedAvatarRef)

        val carol = node()
        val dave = node()
        connect(carol, dave)
        settle(carol, dave)
        dave.runtime.lifecycle.setBlocked(dave.contactId(carol), true)
        carol.runtime.pictures.setOwn(picture(64))
        settle(carol, dave)
        assertNull(dave.contactOf(carol).receivedAvatarRef)
    }

    /** The sweep must wait for a half-done receive: the file exists but its reference is not committed. */
    @Test
    fun theSweepCannotDeleteAPictureWhoseReferenceIsStillBeingSaved() = runBlocking {
        val alice = node()
        val bob = node()
        connect(alice, bob)
        var sweeper: Thread? = null
        var finishedEarly = true
        var ref = ""
        bob.chat.inTransaction {
            ref = bob.runtime.pictures.writeReceived(byteArrayOf(1))
            sweeper = Thread { bob.runtime.pictures.sweep() }.apply {
                start()
                join(500)
                finishedEarly = !isAlive
            }
            bob.chat.installationDao().updateContact(bob.contactOf(alice).copy(receivedAvatarRef = ref))
        }
        sweeper!!.join(5_000)
        assertEquals("the sweep waited for the transaction", false, finishedEarly)
        assertNotNull(bob.runtime.pictures.file(ref))
    }
}
