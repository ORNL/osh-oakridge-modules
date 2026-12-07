package org.sensorhub.impl.sensor.ffmpeg.controls;

import com.botts.api.service.bucket.IBucketService;
import com.botts.api.service.bucket.IBucketStore;
import com.botts.api.service.bucket.IObjectHandler;
import org.junit.Test;
import org.sensorhub.impl.sensor.ffmpeg.controls.hls.HlsStreamHandler;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class HLSControlHandlerRegistryTest {

    @Test
    public void concurrentControlsShareOneHandlerPerBucketService() throws Exception {
        TestBucketService firstService = new TestBucketService();
        TestBucketService recreatedService = new TestBucketService();
        ExecutorService callers = Executors.newFixedThreadPool(50);

        try {
            CountDownLatch ready = new CountDownLatch(50);
            CountDownLatch start = new CountDownLatch(1);
            Set<HlsStreamHandler> resolvedHandlers = ConcurrentHashMap.newKeySet();
            @SuppressWarnings("unchecked")
            Future<HlsStreamHandler>[] futures = new Future[50];

            for (int index = 0; index < futures.length; index++) {
                futures[index] = callers.submit(() -> {
                    ready.countDown();
                    start.await();
                    HlsStreamHandler handler = HLSControl.resolveHlsHandler(firstService);
                    resolvedHandlers.add(handler);
                    return handler;
                });
            }

            ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            for (Future<HlsStreamHandler> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }

            assertEquals(1, resolvedHandlers.size());
            assertEquals(1, firstService.registrationCount.get());

            HlsStreamHandler replacement = HLSControl.resolveHlsHandler(recreatedService);
            assertNotSame(resolvedHandlers.iterator().next(), replacement);
            assertEquals(1, recreatedService.registrationCount.get());
        } finally {
            callers.shutdownNow();
            firstService.shutdown();
            recreatedService.shutdown();
        }
    }

    @Test
    public void hlsAndFileControlsUseDedicatedDaemonExecutorsOutsideCommonPool() throws Exception {
        var hlsField = HLSControl.class.getDeclaredField("HLS_CONTROL_EXECUTOR");
        hlsField.setAccessible(true);
        ExecutorService hlsExecutor = (ExecutorService) hlsField.get(null);

        var fileField = FileControl.class.getDeclaredField("FILE_CONTROL_EXECUTOR");
        fileField.setAccessible(true);
        ExecutorService fileExecutor = (ExecutorService) fileField.get(null);

        assertNotSame(hlsExecutor, fileExecutor);
        String hlsThreadName = hlsExecutor.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
        String fileThreadName = fileExecutor.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
        org.junit.Assert.assertTrue(hlsThreadName.startsWith("OSCAR-hls-control-"));
        org.junit.Assert.assertTrue(fileThreadName.startsWith("OSCAR-file-control-"));
    }

    @Test
    public void listMatchingHlsObjectsScopesCleanupToStreamDirectoryWithoutFullBucketWalk() throws Exception {
        AtomicInteger fullBucketCalls = new AtomicInteger();
        AtomicInteger pagedCalls = new AtomicInteger();
        IBucketStore scopedStore = (IBucketStore) Proxy.newProxyInstance(
                IBucketStore.class.getClassLoader(),
                new Class<?>[]{IBucketStore.class},
                (proxy, method, args) -> {
                    if ("listObjects".equals(method.getName())) {
                        fullBucketCalls.incrementAndGet();
                        throw new AssertionError("Unbounded listObjects must not be called for HLS cleanup");
                    }
                    if ("listObjectsPage".equals(method.getName()) && args != null && args.length == 4) {
                        int call = pagedCalls.incrementAndGet();
                        assertEquals("videos", args[0]);
                        assertEquals("streams/urn-osh-sensor-ffmpeg-lane-01-0/", args[1]);
                        assertEquals(500, args[3]);
                        if (call == 1) {
                            assertEquals("", args[2]);
                            return new IBucketStore.ObjectListingPage(
                                    java.util.List.of(
                                            "streams/urn-osh-sensor-ffmpeg-lane-01-0/live.m3u8",
                                            "streams/urn-osh-sensor-ffmpeg-lane-01-0/live0.ts",
                                            "streams/urn-osh-sensor-ffmpeg-lane-01-0/low.m3u8",
                                            "streams/urn-osh-sensor-ffmpeg-lane-01-0/low0.ts"
                                    ),
                                    true,
                                    "streams/urn-osh-sensor-ffmpeg-lane-01-0/low0.ts"
                            );
                        }
                        assertEquals("streams/urn-osh-sensor-ffmpeg-lane-01-0/low0.ts", args[2]);
                        return new IBucketStore.ObjectListingPage(
                                java.util.List.of(
                                        "streams/urn-osh-sensor-ffmpeg-lane-01-0/live1.ts",
                                        "streams/urn-osh-sensor-ffmpeg-lane-01-0/low.m3u8.tmp",
                                        "streams/urn-osh-sensor-ffmpeg-lane-01-0/master.m3u8",
                                        "streams/urn-osh-sensor-ffmpeg-lane-01-0/unrelated.mp4"
                                ),
                                false,
                                null
                        );
                    }
                    return defaultValue(method.getReturnType());
                });

        var matched = HLSControl.listMatchingHlsObjects(
                scopedStore, "videos", "streams/urn-osh-sensor-ffmpeg-lane-01-0/master.m3u8");
        assertEquals(0, fullBucketCalls.get());
        assertEquals(2, pagedCalls.get());
        assertEquals(java.util.List.of(
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/live.m3u8",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/live0.ts",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/low.m3u8",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/low0.ts",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/live1.ts",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/low.m3u8.tmp",
                "streams/urn-osh-sensor-ffmpeg-lane-01-0/master.m3u8"
        ), matched);

        // Also verify top-level streamName (streamParent == null) uses prefix-scoped listObjectsPage, NEVER listObjects(bucket)!
        AtomicInteger topLevelPagedCalls = new AtomicInteger();
        IBucketStore topLevelStore = (IBucketStore) Proxy.newProxyInstance(
                IBucketStore.class.getClassLoader(),
                new Class<?>[]{IBucketStore.class},
                (proxy, method, args) -> {
                    if ("listObjects".equals(method.getName())) {
                        throw new AssertionError("Unbounded listObjects must NEVER be called even when streamParent is null");
                    }
                    if ("listObjectsPage".equals(method.getName()) && args != null && args.length == 4) {
                        topLevelPagedCalls.incrementAndGet();
                        assertEquals("videos", args[0]);
                        assertEquals("live", args[1]);
                        assertEquals("", args[2]);
                        assertEquals(500, args[3]);
                        return new IBucketStore.ObjectListingPage(
                                java.util.List.of("live.m3u8", "live0.ts"),
                                false,
                                null
                        );
                    }
                    return defaultValue(method.getReturnType());
                });

        var topMatched = HLSControl.listMatchingHlsObjects(topLevelStore, "videos", "live.m3u8");
        assertEquals(1, topLevelPagedCalls.get());
        assertEquals(java.util.List.of("live.m3u8", "live0.ts"), topMatched);
    }

    @Test
    public void formatsRfc8216MasterPlaylistAndEnforcesSubstreamGraceWindow() {
        // 1. Dual-stream RFC 8216 formatting with measured bitrates and dimensions
        String dual = HLSControl.formatMasterPlaylist(
                3_200_000L, 1920, 1080,
                true, 380_000L, 640, 360);
        assertEquals(
                "#EXTM3U\n"
                        + "#EXT-X-VERSION:6\n"
                        + "#EXT-X-INDEPENDENT-SEGMENTS\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080,NAME=\"High\"\n"
                        + "live.m3u8\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=380000,RESOLUTION=640x360,NAME=\"Low\"\n"
                        + "low.m3u8\n",
                dual);

        // 2. Default bandwidth fallbacks (2500000 / 450000) and omitted RESOLUTION when unknown
        String defaultsOnly = HLSControl.formatMasterPlaylist(0L, 0, 0, true, 0L, 0, 0);
        assertTrue(defaultsOnly.contains("#EXT-X-STREAM-INF:BANDWIDTH=2500000,NAME=\"High\"\nlive.m3u8\n"));
        assertTrue(defaultsOnly.contains("#EXT-X-STREAM-INF:BANDWIDTH=450000,NAME=\"Low\"\nlow.m3u8\n"));
        assertFalse(defaultsOnly.contains("RESOLUTION="));

        // 3. Single-variant High-only fallback
        String highOnly = HLSControl.formatMasterPlaylist(2_500_000L, 1280, 720, false, 0L, 0, 0);
        assertTrue(highOnly.contains("live.m3u8"));
        assertFalse(highOnly.contains("low.m3u8"));
        assertFalse(highOnly.contains("NAME=\"Low\""));

        // 4. Readiness & 3-second substream grace window state machine
        long t0 = 10_000L;
        assertNull("Primary not ready must return null (HTTP 404)",
                HLSControl.renderMasterPlaylistState(false, false, true, t0, t0 + 500L,
                        0L, 1920, 1080, 0L, 0, 0));

        assertNull("Primary ready + pending substream within 3s grace window must wait (HTTP 404)",
                HLSControl.renderMasterPlaylistState(true, false, true, t0, t0 + HLSControl.SUBSTREAM_GRACE_WINDOW_MS - 1L,
                        0L, 1920, 1080, 0L, 0, 0));

        String bothReadyEarly = HLSControl.renderMasterPlaylistState(true, true, true, t0, t0 + 400L,
                2_400_000L, 1920, 1080, 420_000L, 640, 360);
        assertNotNull("When both primary and substream are ready, serve dual-variant master immediately",
                bothReadyEarly);
        assertTrue(bothReadyEarly.contains("live.m3u8"));
        assertTrue(bothReadyEarly.contains("low.m3u8"));

        String failedSubstream = HLSControl.renderMasterPlaylistState(true, false, false, t0, t0 + 200L,
                2_400_000L, 1920, 1080, 0L, 0, 0);
        assertNotNull("When substream fails within grace window, fall back immediately to High-only master",
                failedSubstream);
        assertTrue(failedSubstream.contains("live.m3u8"));
        assertFalse(failedSubstream.contains("low.m3u8"));

        String graceExpired = HLSControl.renderMasterPlaylistState(true, false, true, t0, t0 + HLSControl.SUBSTREAM_GRACE_WINDOW_MS,
                2_400_000L, 1920, 1080, 0L, 0, 0);
        assertNotNull("After 3s grace window expires, serve High-only master instead of stalling playback",
                graceExpired);
        assertTrue(graceExpired.contains("live.m3u8"));
        assertFalse(graceExpired.contains("low.m3u8"));
    }

    private static final class TestBucketService implements IBucketService {
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        private final AtomicInteger registrationCount = new AtomicInteger();
        private final IBucketStore store = (IBucketStore) Proxy.newProxyInstance(
                IBucketStore.class.getClassLoader(),
                new Class<?>[]{IBucketStore.class},
                (proxy, method, args) -> defaultValue(method.getReturnType()));

        @Override
        public IBucketStore getBucketStore() {
            return store;
        }

        @Override
        public String getPublicEndpointUrl() {
            return "/bucket";
        }

        @Override
        public ExecutorService getThreadPool() {
            return scheduler;
        }

        @Override
        public void registerObjectHandler(IObjectHandler handler) {
            registrationCount.incrementAndGet();
        }

        @Override
        public void unregisterObjectHandler(IObjectHandler handler) {
        }

        @Override
        public IObjectHandler getObjectHandler(String bucketName, String objectKey) {
            return null;
        }

        @Override
        public IObjectHandler getObjectHandler(String bucketName, String objectKey,
                                               HttpServletRequest request) {
            return null;
        }

        private void shutdown() {
            scheduler.shutdown();
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        return '\0';
    }
}
