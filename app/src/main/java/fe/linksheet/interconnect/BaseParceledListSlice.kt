package fe.linksheet.interconnect

import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.RemoteException
import java.util.ArrayList

/**
 * Kotlin 移植自 LinkSheet/flavors interconnect-core 的 BaseParceledListSlice.java（AOSP 标准实现）。
 *
 * 线格式已对照官方源码核实，不再依赖推断：
 *   writeInt(数量 N)
 *   → 若 N>0：writeParcelableCreator（对 String 为空操作）+ 逐项 writeInt(1) + writeElement
 *   → 若单次 IPC 超出上限（正常域名列表不会触发）：writeInt(0) + writeStrongBinder 分片重取
 *
 * 该源码此前不在 LinkSheet 公开仓库（AIDL 与它以外部 AAR interconnect-core 形式分发），
 * 现从 LinkSheet/flavors 仓库取得权威实现后逐行移植。
 */
abstract class BaseParceledListSlice<T> : Parcelable {

    private var mList: MutableList<T>?
    private var mInlineCountLimit = Int.MAX_VALUE
    private var mHasBeenParceled = false

    constructor(list: List<T>) {
        mList = ArrayList(list)
    }

    protected constructor(p: Parcel, loader: ClassLoader?) {
        val n = p.readInt()
        // 反序列化长度上界校验（审查 #31）：恶意客户端可构造超大 n（如 0x7FFFFFFF），
        // 让 binder 线程在 ArrayList(n) 分配 / 循环里 OOM。每个元素至少消耗 2 个 int
        // （分隔标记 + 内容长度），n 超出「剩余数据量 / 2」即非法。
        if (n < 0 || n > p.dataAvail() / 2) {
            throw android.os.BadParcelableException("Invalid ParceledListSlice size: $n")
        }
        mList = if (n == 0) ArrayList() else ArrayList(n)
        if (n <= 0) return

        val creator = readParcelableCreator(p, loader)
        var listElementClass: Class<*>? = null

        var i = 0
        while (i < n) {
            if (p.readInt() == 0) break
            listElementClass = readVerifyAndAddElement(creator, p, loader, listElementClass)
            i++
        }
        if (i >= n) return

        val retriever: IBinder = p.readStrongBinder()
        while (i < n) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            data.writeInt(i)
            try {
                retriever.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
            } catch (e: RemoteException) {
                return
            }
            while (i < n && reply.readInt() != 0) {
                listElementClass = readVerifyAndAddElement(creator, reply, loader, listElementClass)
                i++
            }
            reply.recycle()
            data.recycle()
        }
    }

    fun getList(): List<T> = mList ?: emptyList()

    fun setInlineCountLimit(maxCount: Int) {
        mInlineCountLimit = maxCount
    }

    private fun readVerifyAndAddElement(
        creator: Parcelable.Creator<*>,
        p: Parcel,
        loader: ClassLoader?,
        listElementClass: Class<*>?
    ): Class<*> {
        val parcelable = readCreator(creator, p, loader)
        val actualClass = parcelable.javaClass
        if (listElementClass != null) {
            verifySameType(listElementClass, actualClass)
        }
        @Suppress("UNCHECKED_CAST")
        mList!!.add(parcelable as T)
        return actualClass
    }

    private fun readCreator(creator: Parcelable.Creator<*>, p: Parcel, loader: ClassLoader?): Any {
        return if (creator is Parcelable.ClassLoaderCreator<*>) {
            @Suppress("UNCHECKED_CAST")
            (creator as Parcelable.ClassLoaderCreator<Any>).createFromParcel(p, loader)
        } else {
            creator.createFromParcel(p)
        }
    }

    private fun verifySameType(expected: Class<*>, actual: Class<*>) {
        if (actual != expected) {
            throw IllegalArgumentException(
                "Can't unparcel type ${actual.name} in list of type ${expected.name}"
            )
        }
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        if (mHasBeenParceled) {
            throw IllegalStateException("Can't Parcel a ParceledListSlice more than once")
        }
        mHasBeenParceled = true

        val list = mList
        val n = list?.size ?: 0
        val callFlags = flags
        dest.writeInt(n)
        if (n > 0) {
            val first = list!![0]!!
            val listElementClass = first.javaClass
            writeParcelableCreator(first, dest)
            var i = 0
            while (i < n && i < mInlineCountLimit && dest.dataSize() < MAX_IPC_SIZE) {
                dest.writeInt(1)
                val parcelable = list[i]!!
                verifySameType(listElementClass, parcelable.javaClass)
                writeElement(parcelable, dest, callFlags)
                i++
            }
            if (i < n) {
                dest.writeInt(0)
                val retriever: Binder = object : Binder() {
                    override fun onTransact(
                        code: Int,
                        data: Parcel,
                        reply: Parcel?,
                        flags: Int
                    ): Boolean {
                        if (code != FIRST_CALL_TRANSACTION) {
                            return super.onTransact(code, data, reply, flags)
                        }
                        if (mList == null) {
                            throw IllegalArgumentException("Attempt to transfer null list, did transfer finish?")
                        }
                        var j = data.readInt()
                        while (j < n && (reply?.dataSize() ?: 0) < MAX_IPC_SIZE) {
                            reply!!.writeInt(1)
                            val parcelable = mList!![j]!!
                            verifySameType(listElementClass, parcelable.javaClass)
                            writeElement(parcelable, reply, callFlags)
                            j++
                        }
                        if (j < n) {
                            reply!!.writeInt(0)
                        } else {
                            mList = null
                        }
                        return true
                    }
                }
                dest.writeStrongBinder(retriever)
            }
        }
    }

    protected abstract fun writeElement(parcelable: T, dest: Parcel, callFlags: Int)

    protected abstract fun writeParcelableCreator(parcelable: T, dest: Parcel)

    protected abstract fun readParcelableCreator(
        from: Parcel,
        loader: ClassLoader?
    ): Parcelable.Creator<*>

    companion object {
        private val MAX_IPC_SIZE: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            IBinder.getSuggestedMaxIpcSizeBytes()
        } else {
            64 * 1024
        }
    }
}
