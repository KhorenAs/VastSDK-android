package com.kinodaran.vast.kit;

import com.kinodaran.vast.core.VastMediaSelectionPolicy;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

public class VastConfigurationJavaTest {
    @Test
    public void javaCanStillConstructAndCopyWithTheElevenParametersFromVersion020() {
        VastConfiguration defaults = new VastConfiguration();
        VastConfiguration configured = new VastConfiguration(
                7, 4.0, 8.0, defaults.getSkipPresentation(), defaults.getClickPresentation(),
                defaults.getPictureInPicture(), defaults.getNowPlaying(), null, null, null, defaults.getMacroValues());
        assertEquals(new VastMediaSelectionPolicy(), configured.getMediaSelectionPolicy());

        VastConfiguration copy = configured.copy(
                9, 4.0, 8.0, configured.getSkipPresentation(), configured.getClickPresentation(),
                configured.getPictureInPicture(), configured.getNowPlaying(), null, null, null, configured.getMacroValues());
        assertEquals(9, copy.getMaxWrapperDepth());
        assertSame(configured.getMediaSelectionPolicy(), copy.getMediaSelectionPolicy());
    }
}
