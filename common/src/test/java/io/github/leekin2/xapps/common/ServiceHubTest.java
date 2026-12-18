package io.github.leekin2.xapps.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Unit tests for ServiceHub lifecycle, generation guards, stale death filtering, and exception isolation. */
public class ServiceHubTest {

    @Before
    public void setUp() {
        ServiceHub.resetForTest();
    }

    @After
    public void tearDown() {
        ServiceHub.resetForTest();
    }

    private static XposedService newFakeService() throws Exception {
        Class<?> iface = Class.forName("io.github.libxposed.service.IXposedService");
        Constructor<XposedService> ctor = XposedService.class.getDeclaredConstructor(iface);
        ctor.setAccessible(true);
        return ctor.newInstance(new Object[]{null});
    }

    @Test
    public void nullListenerRegisterAndUnregisterAreSafe() {
        ServiceHub.register(null);
        ServiceHub.unregister(null);
        assertNull(ServiceHub.current());
    }

    @Test
    public void registerAndUnregisterAreIdempotentAndStopDeliveryAfterUnregister() throws Exception {
        List<XposedService> bound = new ArrayList<>();
        List<XposedService> died = new ArrayList<>();
        XposedServiceHelper.OnServiceListener listener = new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) { bound.add(service); }
            @Override public void onServiceDied(XposedService service) { died.add(service); }
        };

        ServiceHub.register(listener);
        ServiceHub.register(listener); // duplicate register must be idempotent
        assertNull(ServiceHub.current());

        XposedService s1 = newFakeService();
        ServiceHub.dispatchServiceBind(s1);
        assertSame(s1, ServiceHub.current());
        assertEquals(1, bound.size());
        assertSame(s1, bound.get(0));

        // Late-registering listener immediately receives the currently bound service.
        List<XposedService> lateBound = new ArrayList<>();
        XposedServiceHelper.OnServiceListener lateListener = new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) { lateBound.add(service); }
            @Override public void onServiceDied(XposedService service) { }
        };
        ServiceHub.register(lateListener);
        assertEquals(1, lateBound.size());
        assertSame(s1, lateBound.get(0));

        // Unregistered listener stops receiving events; double unregister is safe.
        ServiceHub.unregister(listener);
        ServiceHub.unregister(listener);
        ServiceHub.dispatchServiceDied(s1);
        assertNull(ServiceHub.current());
        assertEquals(0, died.size());
    }

    @Test
    public void staleServiceDeathDoesNotClearOrNotifyWhenNewerServiceIsActive() throws Exception {
        List<XposedService> bound = new ArrayList<>();
        List<XposedService> died = new ArrayList<>();
        XposedServiceHelper.OnServiceListener listener = new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) { bound.add(service); }
            @Override public void onServiceDied(XposedService service) { died.add(service); }
        };
        ServiceHub.register(listener);

        XposedService s1 = newFakeService();
        XposedService s2 = newFakeService();
        ServiceHub.dispatchServiceBind(s1);
        ServiceHub.dispatchServiceBind(s2);
        assertSame(s2, ServiceHub.current());

        // Delayed death callback for old S1 must be completely ignored while S2 is active.
        ServiceHub.dispatchServiceDied(s1);
        assertSame(s2, ServiceHub.current());
        assertEquals(0, died.size());

        // Active S2 death clears current() and notifies listener once.
        ServiceHub.dispatchServiceDied(s2);
        assertNull(ServiceHub.current());
        assertEquals(1, died.size());
        assertSame(s2, died.get(0));
    }

    @Test
    public void reentrantReplacementAndDeathNeverDeliversDeadService() throws Exception {
        XposedService s1 = newFakeService();
        XposedService s2 = newFakeService();
        List<String> events = new ArrayList<>();
        AtomicInteger s1BindCount = new AtomicInteger();

        XposedServiceHelper.OnServiceListener listener = new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService service) {
                if (service == s1) {
                    events.add("bind:s1");
                    if (s1BindCount.incrementAndGet() == 1) {
                        // Replace S1 with S2 and immediately kill S2 while bind(S1) is still on the stack.
                        ServiceHub.dispatchServiceBind(s2);
                        ServiceHub.dispatchServiceDied(s2);
                    }
                } else if (service == s2) {
                    events.add("bind:s2");
                }
            }

            @Override
            public void onServiceDied(XposedService service) {
                events.add(service == s1 ? "died:s1" : "died:s2");
            }
        };

        ServiceHub.register(listener);
        ServiceHub.dispatchServiceBind(s1);

        assertNull(ServiceHub.current());
        assertEquals("Listener must end in a died state rather than stuck on s1",
                "died:s1", events.get(events.size() - 1));
    }

    @Test
    public void listenerExceptionIsIsolatedFromSubsequentListeners() throws Exception {
        List<XposedService> secondBound = new ArrayList<>();
        List<XposedService> secondDied = new ArrayList<>();

        ServiceHub.register(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) { throw new RuntimeException("boom bind"); }
            @Override public void onServiceDied(XposedService service) { throw new RuntimeException("boom died"); }
        });
        ServiceHub.register(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService service) { secondBound.add(service); }
            @Override public void onServiceDied(XposedService service) { secondDied.add(service); }
        });

        XposedService s1 = newFakeService();
        ServiceHub.dispatchServiceBind(s1);
        ServiceHub.dispatchServiceDied(s1);

        assertEquals(1, secondBound.size());
        assertSame(s1, secondBound.get(0));
        assertEquals(1, secondDied.size());
        assertSame(s1, secondDied.get(0));
    }
}
