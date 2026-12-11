package com.rlcmj.worldbackup.qa;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Separate test-only mod; never compiled into the production World Backup jar. */
@Mod(modid = "worldbackup_qa_probe", name = "World Backup QA Probe", version = "1.0",
        acceptedMinecraftVersions = "[1.12.2]", clientSideOnly = true, acceptableRemoteVersions = "*")
public final class QaFrameProbe {
    private static final Logger LOGGER = LogManager.getLogger("WorldBackupQaProbe");
    private final FrameIntervalHistogram histogram = new FrameIntervalHistogram();
    private boolean registered;

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (!registered) {
            MinecraftForge.EVENT_BUS.register(this);
            registered = true;
        }
    }

    @SubscribeEvent
    public void render(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (histogram.recordFrame(System.nanoTime())) {
            String summary = histogram.summary(System.currentTimeMillis());
            histogram.resetWindow();
            LOGGER.info(summary);
        }
    }
}
