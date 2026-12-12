package me.cortex.voxy.client.core.util;

import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import qouteall.imm_ptl.core.portal.Portal;
import qouteall.imm_ptl.core.render.context_management.PortalRendering;

/**
 * Decides whether Voxy should actually draw for a given render system. Immersive Portals renders
 * destination worlds through their own per-dimension LevelRenderers whenever the player looks at a
 * portal; Voxy engines are created for those dimensions (LOD streaming is welcome), but the LOD
 * meshes must only be drawn while the player's view really passes through that dimension.
 *
 * <p>A portal's aperture window collapses toward zero when the view direction runs nearly parallel
 * to the portal's plane (looking across a ceiling portal, an upward-floating portal from below,
 * an edge-on floor portal...). SP then skips the aperture stamp and falls back to a full-screen
 * dest draw, which would paint the destination dimension's LOD across the whole view. Drawing LOD
 * there is suspended in that case; upright-looking portals keep their LOD inside the window.</p>
 *
 * <p>The ground truth for "which dimension is the player really in" is the PLAYER ENTITY, not
 * mc.level: SP's dest-pass machinery swaps both {@code mc.levelRenderer} and {@code mc.level} to
 * the destination, and a stale install can leave them swapped on the main view after the pass
 * ends (the leaving dimension's renderer stays installed). Reading mc.level is then fooled --
 * both fields claim the leaving dimension while the player stands elsewhere, so its LOD keeps
 * painting every frame (the observed residue). The player entity is never swapped by SP.</p>
 */
public final class VoxyPortalViewUtil {
    private VoxyPortalViewUtil() {
    }

    public static boolean shouldRender(ResourceKey<Level> dimensionKey) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        ResourceKey<Level> playerDim = player == null ? null : player.level().dimension();

        if (playerDim == null || !playerDim.equals(dimensionKey)) {
            // The player is NOT in this system's dimension. This system may only draw while SP
            // renders us as a portal destination (a de-localized second view). Anything else --
            // a stale renderer install of another dimension on the main view -- must never draw.
            if (!PortalRendering.isRendering()) {
                return false;
            }
            return checkPortalAperture(dimensionKey);
        }

        // The player is in this system's dimension: an ordinary own-world pass, or a portal
        // view into the player's own dimension (e.g. looking back through the portal after a
        // crossing) -- either way the player's own world, drawn normally.
        return true;
    }

    /**
     * Portal-view geometry gate: the view must look through the portal's PLANE (dot of the view
     * vector and the plane normal large enough) for SP's aperture stamp to confine the draw.
     * When the view runs nearly parallel to the plane, SP skips the stamp and falls back to a
     * full-screen dest draw -- drawing LOD there would paint it across the whole view.
     *
     * <p>ALL three quantities are computed in the SOURCE world frame: the portal's axes and
     * origin live there, and {@code RenderStates.originalCamera} is the un-transformed camera.
     * (PortalRendering.getRenderingCameraPos() would NOT work here -- it transforms the camera
     * INTO the destination frame, and dotting that against source-frame quantities measures
     * garbage: the earlier revisions of this method did exactly that and structurally never
     * passed the threshold.)</p>
     */
    private static boolean checkPortalAperture(ResourceKey<Level> dimensionKey) {
        // 2026-12-11 09:5x: destination LOD RE-ENABLED after the root-cause fixes in Iris/Voxy/SP
        // (dangling pipeline-data binding after a shader reload; SP preparing a stranded pipeline
        // with the raw dimension id instead of Iris' skybox mapping; refcounted pipeline-data
        // sharing so a dest system can draw through the SAME data as the main view). The earlier
        // "horizontal portal leaves pale LOD pixels in the main composite" observation was made
        // while those binding bugs were live, so it must be re-measured before trusting it.
        return checkPortalApertureReal(dimensionKey);
    }

    private static boolean checkPortalApertureReal(ResourceKey<Level> dimensionKey) {
        try {
            Portal portal = PortalRendering.getRenderingPortal();
            if (portal == null) {
                return false;
            }

            Vec3 axisW = portal.getAxisW();
            Vec3 axisH = portal.getAxisH();

            // portal plane normal = axisW x axisH (source frame)
            double nx = axisW.y() * axisH.z() - axisW.z() * axisH.y();
            double ny = axisW.z() * axisH.x() - axisW.x() * axisH.z();
            double nz = axisW.x() * axisH.y() - axisW.y() * axisH.x();
            double normalLen = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (normalLen < 1.0E-5) {
                // Degenerate portal plane -- cannot classify, stay safe.
                return false;
            }
            nx /= normalLen;
            ny /= normalLen;
            nz /= normalLen;

            // The VIEW DIRECTION is the camera's LOOK vector (NOT the portal->camera position
            // difference: standing off-center next to a portal gives that vector a large sideways
            // component even while looking straight through the aperture -- measured 0.26 on a
            // twilight portal looked at head-on, permanently below any sane threshold).
            double vx;
            double vy;
            double vz;
            try {
                org.joml.Vector3fc fwd = qouteall.imm_ptl.core.render.context_management
                    .RenderStates.originalCamera.forwardVector();
                vx = fwd.x();
                vy = fwd.y();
                vz = fwd.z();
            }
            catch (Throwable t) {
                Player player = Minecraft.getInstance().player;
                if (player == null) {
                    return false;
                }
                Vec3 fwd = player.getViewVector(1.0f);
                vx = fwd.x;
                vy = fwd.y;
                vz = fwd.z;
            }
            double viewLen = Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (viewLen < 1.0E-5) {
                return false;
            }
            vx /= viewLen;
            vy /= viewLen;
            vz /= viewLen;

            double dot = Math.abs(nx * vx + ny * vy + nz * vz);

            boolean horizontal = Math.abs(ny) > 0.5;

            // HORIZONTAL PORTALS: LOD is drawn when the view goes through the aperture plane
            // (dot >= 0.2); upright doors use a stricter 0.35. Below these the aperture stamp
            // degenerates and SP falls back to a full-screen dest draw, where LOD would paint
            // across the whole view.
            if (horizontal) {
                return dot >= 0.2;
            }

            return dot >= 0.35;
        } catch (Throwable e) {
            // Immersive Portals is not installed (or changed its internals) -- not a portal view.
            return false;
        }
    }
}
