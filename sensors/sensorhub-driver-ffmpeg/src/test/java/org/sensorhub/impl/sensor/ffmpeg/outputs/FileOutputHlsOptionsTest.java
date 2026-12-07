package org.sensorhub.impl.sensor.ffmpeg.outputs;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FileOutputHlsOptionsTest {

    @Test
    public void usesRfc8216CompliantPlaylistDepthAndDeleteThresholdForRemoteTunnelViewers() {
        Map<String, String> options = FileOutput.hlsMuxerOptionValues();

        int listSize = Integer.parseInt(options.get("hls_list_size"));
        int deleteThreshold = Integer.parseInt(options.get("hls_delete_threshold"));
        int segmentTime = Integer.parseInt(options.get("hls_time"));

        assertTrue("RFC 8216 live playlist must keep >= 6 segments to prevent WAN segment skips", listSize >= 6);
        assertTrue("hls_delete_threshold must retain >= 4 grace segments on disk for slow downloads", deleteThreshold >= 4);
        assertEquals(1, segmentTime);
        assertEquals("mpegts", options.get("hls_segment_type"));

        String flags = options.get("hls_flags");
        assertTrue(flags.contains("delete_segments"));
        assertTrue(flags.contains("independent_segments"));
        assertTrue(flags.contains("temp_file"));
        assertFalse("append_list must stay omitted so restarted streams do not serve stale media",
                flags.contains("append_list"));
    }
}
