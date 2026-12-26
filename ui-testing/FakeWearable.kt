package fi.nikosavola.wearforankidroid.uitest

import android.content.Context
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemAsset
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.rules.ExternalResource

/** Play services' link between the watch and the phone, seen from one of the two and in memory. */
class FakeWearable : ExternalResource() {
  data class Message(val node: String, val path: String, val text: String)

  private class Item(private val path: String, request: PutDataRequest) : DataItem {
    private val bytes = request.data
    val contents = request.assets.mapValues { (_, asset) -> requireNotNull(asset.bytes()) }

    override fun getUri(): Uri = Uri.parse("wear://other-node$path")

    override fun getData(): ByteArray? = bytes

    override fun setData(data: ByteArray?): DataItem = throw UnsupportedOperationException()

    override fun getAssets(): Map<String, DataItemAsset> = contents.mapValues { (key, _) ->
      object : DataItemAsset {
        override fun getId() = "$path#$key"

        override fun getDataItemKey() = key

        override fun freeze() = this

        override fun isDataValid() = true
      }
    }

    override fun freeze() = this

    override fun isDataValid() = true

    fun sameAs(other: Item) =
      bytes.contentEquals(other.bytes) &&
        contents.keys == other.contents.keys &&
        contents.all { (key, value) -> value.contentEquals(other.contents[key]) }
  }

  private val items = ConcurrentHashMap<String, Item>()
  private val assets = ConcurrentHashMap<String, ByteArray>()

  /** Paths of the items put here that changed something, which the other side hears about. */
  val puts = CopyOnWriteArrayList<String>()
  val messages = CopyOnWriteArrayList<Message>()

  /** The ids of the devices in reach. */
  @Volatile var nodes = listOf("other-node")

  /** Devices that lose the connection when something is sent to them. */
  @Volatile var unreachable = emptySet<String>()

  @Volatile var hasCompanion = true

  /** Off models Play services refusing every put. */
  @Volatile var acceptsItems = true

  /** Cuts the transfer of every asset short after this many bytes. */
  @Volatile var assetBytesUntilCut: Int? = null

  val paths: Set<String>
    get() = items.keys.toSet()

  fun item(path: String): DataItem = requireNotNull(items[path]) { "no $path among $paths" }

  /** The contents of the asset an item holds under [key]. */
  fun asset(path: String, key: String): ByteArray {
    val asset = DataMapItem.fromDataItem(item(path)).dataMap.getAsset(key)
    return requireNotNull(assets[asset?.digest.orEmpty()]) { "no $key on $path" }
  }

  /** Leaves an item in the link as the other side would, without telling anyone. */
  fun hold(path: String, fill: PutDataMapRequest.() -> Unit): DataItem =
    store(PutDataMapRequest.create(path).apply(fill).asPutDataRequest())

  /** The other side puts an item, and [service] hears of it. */
  fun send(service: WearableListenerService, path: String, fill: PutDataMapRequest.() -> Unit) =
    changed(service, DataEvent.TYPE_CHANGED, hold(path, fill))

  /** The other side takes an item back, and [service] hears of it. */
  fun withdraw(service: WearableListenerService, path: String) =
    changed(service, DataEvent.TYPE_DELETED, requireNotNull(items.remove(path)))

  fun sendMessage(service: WearableListenerService, path: String, text: String = "") {
    val message =
      mockk<MessageEvent> {
        every { getPath() } returns path
        every { data } returns text.toByteArray()
        every { sourceNodeId } returns "other-node"
      }
    asPlayServices { service.onMessageReceived(message) }
  }

  private fun changed(service: WearableListenerService, type: Int, item: DataItem) {
    val event =
      mockk<DataEvent> {
        every { getType() } returns type
        every { dataItem } returns item
      }
    val buffer =
      mockk<DataEventBuffer>(relaxed = true) {
        every { count } returns 1
        every { iterator() } answers { mutableListOf(event).iterator() }
      }
    asPlayServices { service.onDataChanged(buffer) }
  }

  // Play services calls a listener on a thread of its own.
  private fun asPlayServices(call: () -> Unit) {
    var failure: Throwable? = null
    thread { runCatching(call).onFailure { failure = it } }.join()
    failure?.let { throw it }
  }

  private fun store(request: PutDataRequest): Item {
    val path = requireNotNull(request.uri.path)
    return Item(path, request).also { item ->
      items[path] = item
      item.contents.forEach { (key, bytes) -> assets["$path#$key"] = bytes }
    }
  }

  override fun before() {
    mockkStatic(Wearable::class)
    every { Wearable.getDataClient(any<Context>()) } returns dataClient()
    every { Wearable.getMessageClient(any<Context>()) } returns
      mockk<MessageClient> {
        every { sendMessage(any(), any(), any()) } answers
          {
            val message = Message(arg(0), arg(1), String(arg<ByteArray>(2)))
            if (message.node in unreachable) {
              Tasks.forException(IOException("${message.node} is gone"))
            } else {
              messages += message
              Tasks.forResult(messages.size)
            }
          }
      }
    every { Wearable.getNodeClient(any<Context>()) } returns
      mockk<NodeClient> { every { connectedNodes } answers { Tasks.forResult(nodes.map(::node)) } }
    every { Wearable.getCapabilityClient(any<Context>()) } returns
      mockk<CapabilityClient> {
        every { getCapability(any(), any()) } answers
          {
            val installed = if (hasCompanion) nodes.map(::node).toSet() else emptySet()
            Tasks.forResult(mockk { every { getNodes() } returns installed })
          }
      }
  }

  override fun after() = unmockkStatic(Wearable::class)

  private fun node(id: String) =
    mockk<Node> {
      every { getId() } returns id
      every { displayName } returns id
      every { isNearby } returns true
    }

  private fun dataClient() =
    mockk<DataClient> {
      every { putDataItem(any()) } answers { put(firstArg()) }
      every { getDataItems() } answers { found { true } }
      every { getDataItems(any()) } answers { found { it == firstArg<Uri>().path } }
      every { getDataItems(any(), any()) } answers
        {
          val prefix = requireNotNull(firstArg<Uri>().path)
          val exact = secondArg<Int>() == DataClient.FILTER_LITERAL
          found { if (exact) it == prefix else it.startsWith(prefix) }
        }
      every { deleteDataItems(any()) } answers
        {
          Tasks.forResult(if (items.remove(firstArg<Uri>().path) != null) 1 else 0)
        }
      every { getFdForAsset(any<Asset>()) } answers { open(firstArg()) }
    }

  private fun put(request: PutDataRequest): Task<DataItem> {
    if (!acceptsItems) return Tasks.forException(IOException("Play services is not available"))
    val before = items[request.uri.path]
    val item = store(request)
    if (before == null || !before.sameAs(item)) puts += requireNotNull(request.uri.path)
    return Tasks.forResult(item)
  }

  private fun found(matches: (String) -> Boolean): Task<DataItemBuffer> {
    val found = items.filterKeys(matches).values.toMutableList<DataItem>()
    return Tasks.forResult(
      mockk(relaxed = true) { every { iterator() } answers { found.iterator() } },
    )
  }

  private fun open(asset: Asset): Task<DataClient.GetFdForAssetResponse> {
    val bytes = requireNotNull(assets[asset.digest]) { "no asset ${asset.digest}" }
    val cut = assetBytesUntilCut
    val stream = if (cut == null) bytes.inputStream() else CutStream(bytes.inputStream(), cut)
    return Tasks.forResult(mockk { every { inputStream } returns stream })
  }

  private class CutStream(private val whole: InputStream, private var left: Int) : InputStream() {
    override fun read(): Int {
      if (left-- <= 0) throw IOException("connection lost")
      return whole.read()
    }
  }
}

// The bytes given to createFromBytes, which only the library itself reads.
private fun Asset.bytes(): ByteArray? = zza()
