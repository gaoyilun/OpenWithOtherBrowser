package fe.linksheet.interconnect

import android.os.Parcel
import android.os.Parcelable
import java.util.Collections

/**
 * LinkSheet Interconnect 契约里的字符串列表 parcelable。
 *
 * 完整移植自 LinkSheet/flavors interconnect-core 的 StringParceledListSlice.java，
 * 与官方线格式 100% 一致（已对照官方源码核实，不再依赖推断）：
 *   - writeElement       → reply.writeString
 *   - writeParcelableCreator → 空操作（与官方一致）
 *   - readParcelableCreator  → Parcel.STRING_CREATOR
 *   - CREATOR 为 ClassLoaderCreator（与官方一致，保证跨进程用正确 classloader 还原）
 *
 * 注意：Kotlin 中若类有主构造器，次构造器不能直接 super(...)，故此处不设主构造器，
 * 两个次构造器分别委托给 BaseParceledListSlice 的主/次构造器，与官方 Java 结构一致。
 */
class StringParceledListSlice : BaseParceledListSlice<String> {

    constructor(list: List<String>) : super(list)

    private constructor(p: Parcel, loader: ClassLoader?) : super(p, loader)

    override fun writeElement(parcelable: String, dest: Parcel, callFlags: Int) {
        dest.writeString(parcelable)
    }

    override fun writeParcelableCreator(parcelable: String, dest: Parcel) {
        // String 不需要写 creator（与官方一致：空实现）
    }

    override fun readParcelableCreator(from: Parcel, loader: ClassLoader?): Parcelable.Creator<*> {
        return Parcel.STRING_CREATOR
    }

    companion object {
        @JvmField
        val CREATOR: Parcelable.ClassLoaderCreator<StringParceledListSlice> =
            object : Parcelable.ClassLoaderCreator<StringParceledListSlice> {
                override fun createFromParcel(source: Parcel): StringParceledListSlice =
                    StringParceledListSlice(source, null)

                override fun createFromParcel(
                    source: Parcel,
                    loader: ClassLoader?
                ): StringParceledListSlice = StringParceledListSlice(source, loader)

                override fun newArray(size: Int): Array<StringParceledListSlice?> =
                    arrayOfNulls(size)
            }

        fun emptyList(): StringParceledListSlice =
            StringParceledListSlice(Collections.emptyList())
    }
}
