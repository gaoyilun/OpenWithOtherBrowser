package fe.linksheet.interconnect;

import fe.linksheet.interconnect.StringParceledListSlice;

// 事务 ID 必须与官方 interconnect-core 一致：onSelectedDomainsRetrieved = 1
interface ISelectedDomainsCallback {
    void onSelectedDomainsRetrieved(in StringParceledListSlice domains) = 1;
}
