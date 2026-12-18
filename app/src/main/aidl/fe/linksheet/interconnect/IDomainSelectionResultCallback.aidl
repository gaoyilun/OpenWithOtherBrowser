package fe.linksheet.interconnect;

import fe.linksheet.interconnect.StringParceledListSlice;

// 事务 ID 必须与官方 interconnect-core 一致：
//   onDomainSelectionConfirmed = 1
//   onDomainSelectionCancelled = 2
//   onSomeDomainsSelected      = 3
interface IDomainSelectionResultCallback {
    void onDomainSelectionConfirmed() = 1;
    void onDomainSelectionCancelled() = 2;
    void onSomeDomainsSelected(in StringParceledListSlice domains) = 3;
}
