// 与 LinkSheet 保持完全一致的 AIDL 包名、描述符、方法签名与事务 ID，
// 第三方无需改动即可调用。
//
// 关键：事务 ID 必须与官方 interconnect-core (LinkSheet/flavors) 完全一致，
// 否则 Stub.onTransact 路由错乱、调用直接失败。官方显式指定：
//   getSelectedDomainsAsync = 3
//   selectDomains           = 2
//   selectDomainsWithCallback= 4
// （事务 ID 1 在官方历史版本中被占用后废弃，故从这里开始。）
package fe.linksheet.interconnect;

import android.content.ComponentName;
import fe.linksheet.interconnect.ISelectedDomainsCallback;
import fe.linksheet.interconnect.IDomainSelectionResultCallback;
import fe.linksheet.interconnect.StringParceledListSlice;

interface ILinkSheetService {
    void getSelectedDomainsAsync(String packageName, in ISelectedDomainsCallback callback) = 3;
    void selectDomains(String packageName, in StringParceledListSlice domains, in ComponentName componentName) = 2;
    void selectDomainsWithCallback(String packageName, in StringParceledListSlice domains,
            in ComponentName componentName, in IDomainSelectionResultCallback callback) = 4;
}
