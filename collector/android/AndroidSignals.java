package com.nyangi.proctor.collector;

import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.os.SystemClock;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.CellSignalStrength;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/** API 30+. Pass current Android callbacks; no identities, locations or packets are serialized. */
public final class AndroidSignals {
    private AndroidSignals() {}

    private static void metric(JSONObject out, String key, int v, int low, int high)
            throws JSONException {
        if (v >= low && v <= high) out.put(key, v);
    }

    // Call at a window boundary. Do not poll for fresh scans inside this method.
    public static JSONObject sample(String session, WifiInfo wifi, List<CellInfo> cells,
                                    Integer admittedBleCount) throws JSONException {
        long now = SystemClock.elapsedRealtime();
        JSONObject out = new JSONObject().put("session", session).put("ms", now);
        if (admittedBleCount != null && admittedBleCount >= 0)
            out.put("admitted_ble", admittedBleCount);
        if (wifi != null) {
            metric(out, "wifi_dbm", wifi.getRssi(), -126, -1);
            metric(out, "wifi_mhz", wifi.getFrequency(), 2400, 7125);
            metric(out, "rx_mbps", wifi.getRxLinkSpeedMbps(), 1, 100000);
            metric(out, "tx_mbps", wifi.getTxLinkSpeedMbps(), 1, 100000);
        }
        long totalTx = TrafficStats.getTotalTxBytes(), totalRx = TrafficStats.getTotalRxBytes();
        long cellTx = TrafficStats.getMobileTxBytes(), cellRx = TrafficStats.getMobileRxBytes();
        if (totalTx >= 0) out.put("host_tx", totalTx);
        if (totalRx >= 0) out.put("host_rx", totalRx);
        if (cellTx >= 0) out.put("host_cell_tx", cellTx);
        if (cellRx >= 0) out.put("host_cell_rx", cellRx);
        if (cells != null) {
            for (CellInfo info : cells) {
                if (!info.isRegistered()) continue;
                long age = now - info.getTimestampMillis();
                if (age < 0 || age > 2000) continue;
                if (info instanceof CellInfoLte) {
                    CellSignalStrengthLte s = ((CellInfoLte) info).getCellSignalStrength();
                    metric(out, "lte_rsrp", s.getRsrp(), -140, -43);
                    metric(out, "lte_rsrq", s.getRsrq(), -34, 3);
                    metric(out, "lte_rssnr", s.getRssnr(), -20, 30);
                    out.put("lte_age_ms", age);
                } else if (info instanceof CellInfoNr) {
                    CellSignalStrength s = ((CellInfoNr) info).getCellSignalStrength();
                    if (s instanceof CellSignalStrengthNr) {
                        CellSignalStrengthNr n = (CellSignalStrengthNr) s;
                        metric(out, "nr_rsrp", n.getSsRsrp(), -156, -31);
                        metric(out, "nr_rsrq", n.getSsRsrq(), -43, 20);
                        metric(out, "nr_sinr", n.getSsSinr(), -23, 40);
                        out.put("nr_age_ms", age);
                    }
                }
            }
        }
        return out;
    }
}
