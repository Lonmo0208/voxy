package me.cortex.voxy.client;

import me.cortex.voxy.common.Logger;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * Development helper: -Dvoxy.autoshot=6000,12900,18000 runs a scripted comparison screenshot sequence once the world
 * is loaded (creative, clear weather, then for each time value: set time, teleport to the reference vantage and
 * capture a screenshot). Used to verify the lod rendering against the iris 1.11.7 baseline without depending on
 * input automation.
 */
public class DebugAutoShot {
    private static final String X = "-133.5";
    private static final String Y = Boolean.getBoolean("voxy.autoshotDown") ? "74" : (Boolean.getBoolean("voxy.autoshotHigh") ? "180" : "74");
    private static final String Z = "100";
    private static final String FACING = Boolean.getBoolean("voxy.autoshotDown") ? "-133.5 0 100.5" : (Boolean.getBoolean("voxy.autoshotHigh") ? "-133.5 100 130" : "-133.5 62 400");

    public static void init() {
        String spec = System.getProperty("voxy.autoshot");
        if (spec == null || spec.isBlank()) {
            return;
        }
        String[] times = spec.split(",");
        Logger.info("[autoshot] armed for times: " + String.join(", ", times));
        ClientTickEvents.END_CLIENT_TICK.register(new ClientTickEvents.EndTick() {
            private int tick;

            @Override
            public void onEndTick(Minecraft mc) {
                if (mc.player == null || mc.level == null) {
                    this.tick = 0;
                    return;
                }
                this.tick++;
                if (this.tick == 40) this.cmd(mc, "gamemode creative");
                if (this.tick == 44) this.cmd(mc, "weather clear");
                if (this.tick == 46) this.cmd(mc, "gamerule doDaylightCycle false");
                if (this.tick == 50) this.cmd(mc, "tp @s " + X + " " + Y + " " + Z + " facing " + FACING);

                //Wait for the chunks around the vantage to build, then per time value: set time, teleport again
                //(the player sinks while waiting) and capture one tick after the teleport
                int base = 120;
                int stage = 40;
                int idx = (this.tick - base) / stage;
                int sub = (this.tick - base) % stage;
                if (this.tick >= base && idx >= 0 && idx < times.length) {
                    if (sub == 0) this.cmd(mc, "time set " + times[idx].trim());
                    if (sub == 30) this.cmd(mc, "tp @s " + X + " " + Y + " " + Z + " facing " + FACING);
                    if (sub == 31) {
                        Screenshot.grab(mc, false);
                        Logger.info("[autoshot] captured t=" + times[idx].trim());
                    }
                }
            }

            private void cmd(Minecraft mc, String command) {
                if (mc.player != null && mc.player.connection != null) {
                    mc.player.connection.sendCommand(command);
                }
            }
        });
    }
}
