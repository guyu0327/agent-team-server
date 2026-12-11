package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 回合时长限制的钳制、旧快照回落与保存校验（空闲超时为后加字段，存量快照无该键） */
class CoordinationLimitsServiceTest {

    private CoordinationLimitsService service(Map<String, String> backing) {
        return new CoordinationLimitsService(new SettingsStore(null) {
            @Override
            public String read(String key) {
                return backing.get(key);
            }

            @Override
            public void write(String key, String value) {
                backing.put(key, value);
            }
        });
    }

    @Test
    void 无配置时返回默认值() {
        CoordinationLimitsService.Limits l = service(new HashMap<>()).load();
        assertEquals(60, l.overallMinutes());
        assertEquals(5, l.memberMinutes());
        assertEquals(5, l.idleMinutes());
    }

    @Test
    void 存量快照无空闲键时回落默认空闲而不是钳到下限() {
        Map<String, String> backing = new HashMap<>();
        backing.put("coordination.limits", "{\"overallMinutes\":90,\"memberMinutes\":8}");
        CoordinationLimitsService.Limits l = service(backing).load();
        assertEquals(90, l.overallMinutes());
        assertEquals(8, l.memberMinutes());
        assertEquals(5, l.idleMinutes());
    }

    @Test
    void 越界值按各字段上限钳制() {
        Map<String, String> backing = new HashMap<>();
        backing.put("coordination.limits",
                "{\"overallMinutes\":99999,\"memberMinutes\":99999,\"idleMinutes\":99999}");
        CoordinationLimitsService.Limits l = service(backing).load();
        assertEquals(1440, l.overallMinutes());
        assertEquals(120, l.memberMinutes());
        assertEquals(60, l.idleMinutes());
    }

    @Test
    void 坏数据回落默认值() {
        Map<String, String> backing = new HashMap<>();
        backing.put("coordination.limits", "not-json");
        CoordinationLimitsService.Limits l = service(backing).load();
        assertEquals(new CoordinationLimitsService.Limits(60, 5, 5), l);
    }

    @Test
    void 保存校验空闲范围并往返一致() {
        Map<String, String> backing = new HashMap<>();
        CoordinationLimitsService svc = service(backing);
        assertThrows(ApiException.class, () -> svc.save(60, 5, 0));
        assertThrows(ApiException.class, () -> svc.save(60, 5, 61));
        svc.save(30, 10, 3);
        assertEquals(new CoordinationLimitsService.Limits(30, 10, 3), svc.load());
    }
}
