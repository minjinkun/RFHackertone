package com.nyangi.proctor.collector;

import java.util.Collections;
import java.util.Set;
import static com.nyangi.proctor.collector.BleAdmission.Result.*;
import static com.nyangi.proctor.collector.BleAdmission.Mode.*;

// Format fixtures only. No measured identifier is embedded here.
public final class BleAdmissionTest {
    public static void main(String[] args) {
        byte[] apple = new byte[23];
        apple[0] = 2;
        apple[1] = 21;
        apple[18] = (byte) 255;
        apple[21] = 3;
        byte[] eddy = new byte[20];
        eddy[17] = 42;
        Set<String> fixed = Collections.singleton("ibeacon:00000000000000000000000000000000:65280:3");
        Set<String> temp = Collections.singleton("uid:00000000000000000000:00000000002a");
        BleAdmission filter = new BleAdmission("s",1,5,true,PHONE,fixed,temp);
        assert filter.check("s",1,apple,null) == DROP_ATTENDANCE;
        assert filter.check("s",4,null,eddy) == DROP_ATTENDANCE;
        assert filter.check("s",5,null,eddy) == DROP_INVALID;
        assert filter.check("s",4,apple,eddy) == DROP_INVALID;
        assert filter.check("s",4,new byte[12],null) == DROP_INVALID;
        assert filter.check("t",4,apple,null) == DROP_INVALID;
        apple[21]++;
        assert filter.check("s",2,apple,null) == NEEDS_LOCATION;
        eddy[17]++;
        assert filter.check("s",2,null,eddy) == NEEDS_LOCATION;
        assert new BleAdmission("s",1,5,false,FIXED,fixed,null).check("s",2,apple,null) == DROP_INVALID;
        assert new BleAdmission("s",1,5,true,PHONE,fixed,null).check("s",2,apple,null) == DROP_INVALID;
        assert new BleAdmission("s",1,5,true,FIXED,null,null).check("s",2,apple,null) == DROP_INVALID;
        System.out.println("BLE format and admission checks passed");
    }
}
