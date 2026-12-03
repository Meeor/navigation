package dev.navigation.client;

import org.joml.Matrix4f;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.navigation.path.Pathfinder.Action;
import dev.navigation.path.Pathfinder.ActionType;
import dev.navigation.path.Pathfinder.Vec;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

final class NavigationRenderer {
    private static final int ROUTE_BLUE = 0xff2997ef;
    private static final int ARROW_BLUE = 0xff145fac;
    private static final int GOAL_GREEN = 0xff65ef96;
    private static final int BREAK_RED = 0xfff65a57;
    private static final int PLACE_YELLOW = 0xffffda4f;
    private static final double ACTION_BOX_PADDING = .006;
    private static final VoxelShape GOAL_BOX = Shapes.box(0, 0, 0, 1, 2, 1);
    private static final VoxelShape ACTION_BOX = Shapes.box(-ACTION_BOX_PADDING, -ACTION_BOX_PADDING,
            -ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING);
    private static final VoxelShape TALL_ACTION_BOX = Shapes.box(-ACTION_BOX_PADDING, -ACTION_BOX_PADDING,
            -ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 2 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING);
    private static final Identifier PICKAXE_ICON = Identifier.withDefaultNamespace("textures/item/iron_pickaxe.png");
    private static final Identifier STONE_ICON = Identifier.withDefaultNamespace("textures/block/stone.png");
    private static final Identifier WATER_BUCKET_ICON = Identifier.withDefaultNamespace("textures/item/water_bucket.png");
    private static final Identifier HEART_ICON = Identifier.withDefaultNamespace("textures/gui/sprites/hud/heart/full.png");
    private static final Identifier BARRIER_ICON = Identifier.withDefaultNamespace("textures/item/barrier.png");
    private static final Identifier DAMAGE_ICON = Identifier.withDefaultNamespace("textures/mob_effect/instant_damage.png");
    private static final Identifier OAK_DOOR_ICON = Identifier.withDefaultNamespace("textures/item/oak_door.png");
    private static final Identifier OAK_TRAPDOOR_ICON = Identifier.withDefaultNamespace("textures/block/oak_trapdoor.png");
    private static final double WALK_RADIUS = .25;
    private static final double WALK_LIFT = WALK_RADIUS + .063;
    private static final double FLIGHT_RADIUS = .16;
    private static final double FLIGHT_LIFT = .22;
    private static final double TUBE_DIAGONAL = Math.sqrt(.5);
    private static final double[] TUBE_RING_U = {1, TUBE_DIAGONAL, 0, -TUBE_DIAGONAL, -1, -TUBE_DIAGONAL, 0, TUBE_DIAGONAL};
    private static final double[] TUBE_RING_V = {0, TUBE_DIAGONAL, 1, TUBE_DIAGONAL, 0, -TUBE_DIAGONAL, -1, -TUBE_DIAGONAL};
    private static final double MAX_STEP_DRAW_RUN = .28;
    private static final double MIN_RUN = 1e-4;
    private static final double ARROW_SPEED = 5.0;
    private static final int GOAL_NAME_MAX_WIDTH = 160;
    private static final int GOAL_NAME_MARGIN = 4;
    private static final int GOAL_NAME_PADDING = 3;
    private NavigationRenderer() {}

    static void renderMeshes(LevelRenderContext context, NavigationController route) {
        var client = Minecraft.getInstance();
        PoseStack matrices = context.poseStack();
        if (client.level == null || matrices == null) return;
        var destination = route.destination();
        boolean active = destination != null && client.level == route.activeWorld();
        List<List<Vec>> exploration = client.level == route.explorationWorld() ? route.explorationPaths() : List.of();
        if (!active && exploration.isEmpty()) return;
        CameraRenderState view = context.levelState().cameraRenderState;
        Vec3 camera = view.pos;
        SubmitNodeCollector submits = context.submitNodeCollector();
        double seconds = (System.nanoTime() / 1_000_000 % 120_000) / 1000.0;
        boolean flight = route.flightRoute();
        if (active) {
            double goalDistance = camera.distanceToSqr(destination.x() + .5, destination.y() + 1, destination.z() + .5);
            List<Action> actions = route.nextActions();
            List<ActionBox> boxes = new ArrayList<>();
            for (Action action : actions) {
                int color = actionBoxColor(action);
                if (color == 0 || !actionInRange(action, camera)) continue;
                int height = actionBoxHeight(client.level, action);
                if (height != 0) boxes.add(new ActionBox(action, color, height));
            }
            Vec3 player = client.player == null ? camera : client.player.position();
            List<Vec> path = route.remainingPath();
            submits.submitCustomGeometry(matrices, RenderTypes.debugQuads(), (entry, surfaces) -> {
                renderTubeRoute(surfaces, entry, camera, player, path, seconds, flight);
                if (goalDistance < 96 * 96) {
                    int alpha = (int) Math.round(255 * (.25 + .15 * Math.sin(seconds * 3)));
                    renderBoxFill(surfaces, entry, camera, destination.x(), destination.y(), destination.z(), 2, 0,
                            alpha << 24 | 0x46e68c);
                }
                for (ActionBox box : boxes) {
                    Action action = box.action();
                    renderBoxFill(surfaces, entry, camera, action.x(), action.y(), action.z(), box.height(),
                            ACTION_BOX_PADDING, (box.color() & 0xffffff) | 0x33000000);
                }
            });
            if (goalDistance < 96 * 96) {
                submitOutline(submits, matrices, camera, GOAL_BOX, destination.x(), destination.y(), destination.z(),
                        RenderTypes.lines(), GOAL_GREEN, 1.6f);
            }
            if (route.debug()) {
                List<Vec> nodes = route.debugNodes();
                submits.submitCustomGeometry(matrices, RenderTypes.lines(), (entry, lines) -> {
                    for (Vec node : nodes) {
                        if (camera.distanceToSqr(node.x(), node.y(), node.z()) < 48 * 48) {
                            line(lines, entry, camera, node,
                                    new Vec(node.x(), node.y() + .20, node.z()), 0xff6aa4ff, 1.2f);
                        }
                    }
                });
            }
            for (ActionBox box : boxes) {
                Action action = box.action();
                VoxelShape shape = box.height() == 2 ? TALL_ACTION_BOX : ACTION_BOX;
                submitOutline(submits, matrices, camera, shape, action.x(), action.y(), action.z(),
                        RenderTypes.lines(), box.color(), 2.2f);
            }
            renderOccludedBreaks(submits, matrices, view, route, client.font, actions);
            for (Action action : actions) renderActionIcon(client, submits, matrices, view, route, action);
        }
        if (!exploration.isEmpty()) {
            submits.submitCustomGeometry(matrices, RenderTypes.linesTranslucent(), (entry, lines) ->
                    renderExploration(lines, entry, camera, exploration, seconds, flight));
        }
    }

    private record ActionBox(Action action, int color, int height) {}

    static List<Vec> bevelSteps(List<Vec> path) {
        List<Vec> adjusted = null;
        for (int i = 1; i + 1 < path.size(); i++) {
            Vec a = path.get(i - 1), corner = path.get(i), b = path.get(i + 1);
            double rise = b.y() - a.y();
            double walk = horizontalDistance(a, b);
            if (Math.abs(rise) < .10 || Math.abs(rise) > .6001 || walk < .08 || walk > 1.5) continue;
            boolean stepUp = rise > 0 && sameColumn(a, corner) && Math.abs(corner.y() - b.y()) < .001;
            boolean stepDown = rise < 0 && sameColumn(corner, b) && Math.abs(corner.y() - a.y()) < .001;
            if (stepUp || stepDown) {
                if (adjusted == null) adjusted = new ArrayList<>(path);
                // Use the clear space next to the lower stance to slope around the riser.
                double ramp = Math.min(.90, MAX_STEP_DRAW_RUN / walk);
                Vec side = interpolate(a, b, stepUp ? ramp : 1 - ramp);
                adjusted.set(i, new Vec(side.x(), corner.y(), side.z()));
            }
        }
        return adjusted == null ? path : adjusted;
    }

    private static boolean sameColumn(Vec a, Vec b) {
        return Math.abs(a.x() - b.x()) < .001 && Math.abs(a.z() - b.z()) < .001;
    }

    private static double horizontalDistance(Vec a, Vec b) {
        return Math.hypot(b.x() - a.x(), b.z() - a.z());
    }

    static void renderName(GuiGraphicsExtractor context, NavigationController route, ScreenRectangle notices) {
        var client = Minecraft.getInstance();
        var destination = route.destination();
        if (destination == null || client.player == null || client.level != route.activeWorld()) return;
        var camera = NavigationGameClient.camera(client);
        var goal = new Vec3(destination.x() + .5, destination.y(), destination.z() + .5);
        Vec3 anchor = goal.add(0, 2.23, 0);
        if (anchor.subtract(camera.position()).dot(new Vec3(camera.forwardVector())) <= .05) return;
        Vec3 screen = client.gameRenderer.projectPointToScreen(anchor);
        long meters = Math.round(goal.distanceTo(client.player.position()));
        renderGoalName(context, client.font, destination.name(), meters, screen, notices);
    }

    private static void renderTubeRoute(VertexConsumer surfaces, PoseStack.Pose entry, Vec3 camera,
                                          Vec3 player, List<Vec> rawPath, double seconds, boolean flight) {
        List<Vec> path = flight ? rawPath : bevelSteps(rawPath);
        if (path.size() < 2) return;
        double radius = flight ? FLIGHT_RADIUS : WALK_RADIUS;
        double lift = flight ? FLIGHT_LIFT : WALK_LIFT;
        double travelled = 0;
        double nextArrow = projectOntoRoute(player, path) + positiveModulo(seconds, 1) * ARROW_SPEED;
        TubeFrame start = null;
        for (int i = 1; i < path.size(); i++) {
            Vec a = path.get(i - 1), b = path.get(i);
            Vec3 delta = tubeDelta(a, b);
            double length = delta.length();
            if (length < MIN_RUN) continue;
            Vec3 forward = delta.scale(1 / length);
            if (start == null) start = tubeFrame(forward, null);
            Vec3 tangent = forward;
            if (i + 1 < path.size()) {
                Vec3 next = tubeDelta(b, path.get(i + 1));
                Vec3 joint = forward.add(next.normalize());
                if (joint.lengthSqr() >= MIN_RUN * MIN_RUN) tangent = joint.normalize();
            }
            TubeFrame end = tubeFrame(tangent, start);
            Vec liftedA = new Vec(a.x(), a.y() + lift, a.z());
            Vec3 toCamera = new Vec3(camera.x - liftedA.x(), camera.y - liftedA.y(), camera.z - liftedA.z());
            double projection = toCamera.dot(forward);
            Vec3 radial = toCamera.subtract(forward.scale(projection));
            double available = 64 * 64 - radial.lengthSqr();
            if (available > 0) {
                double extent = Math.sqrt(available);
                double visibleStart = Math.max(0, projection - extent);
                double visibleEnd = Math.min(length, projection + extent);
                if (visibleEnd - visibleStart >= MIN_RUN) {
                    drawTubeSegment(surfaces, entry, camera, tubeOffset(liftedA, forward, visibleStart),
                            tubeOffset(liftedA, forward, visibleEnd),
                            start.interpolate(end, visibleStart / length), start.interpolate(end, visibleEnd / length),
                            radius, travelled == 0 && visibleStart == 0,
                            i == path.size() - 1 && visibleEnd == length);
                    double firstVisible = travelled + visibleStart;
                    if (nextArrow < firstVisible) {
                        nextArrow += Math.ceil((firstVisible - nextArrow) / ARROW_SPEED) * ARROW_SPEED;
                    }
                    Vec3 facing = radial.lengthSqr() < MIN_RUN * MIN_RUN
                            ? tubeFrame(forward, null).side() : radial.normalize();
                    Vec3 side = forward.cross(facing);
                    while (nextArrow < travelled + visibleEnd) {
                        Vec center = tubeOffset(liftedA, forward, nextArrow - travelled);
                        drawTubeArrow(surfaces, entry, camera, tubeOffset(center, facing, radius + .012), forward, side);
                        nextArrow += ARROW_SPEED;
                    }
                }
            }
            travelled += length;
            // Reuse the same oriented ring for the next segment so corners have no gap.
            start = end;
        }
    }

    private record TubeFrame(Vec3 side, Vec3 up) {
        TubeFrame interpolate(TubeFrame other, double t) {
            if (t == 0) return this;
            if (t == 1) return other;
            return new TubeFrame(side.lerp(other.side, t), up.lerp(other.up, t));
        }
    }

    private static Vec3 tubeDelta(Vec from, Vec to) {
        return new Vec3(to.x() - from.x(), to.y() - from.y(), to.z() - from.z());
    }

    private static TubeFrame tubeFrame(Vec3 forward, TubeFrame previous) {
        Vec3 axis = previous == null
                ? (Math.abs(forward.y) < .99 ? new Vec3(-forward.z, 0, forward.x) : new Vec3(1, 0, 0))
                : previous.side();
        Vec3 side = axis.subtract(forward.scale(axis.dot(forward)));
        if (side.lengthSqr() < MIN_RUN * MIN_RUN && previous != null) {
            Vec3 up = previous.up();
            side = up.subtract(forward.scale(up.dot(forward)));
        }
        side = side.normalize();
        return new TubeFrame(side, forward.cross(side));
    }

    private static void drawTubeSegment(VertexConsumer out, PoseStack.Pose entry, Vec3 camera, Vec a, Vec b,
                                   TubeFrame start, TubeFrame end, double radius, boolean closeStart, boolean closeEnd) {
        Vec firstA = tubeRingPoint(a, start, 0, radius), firstB = tubeRingPoint(b, end, 0, radius);
        Vec previousA = firstA, previousB = firstB;
        double sideLight = (tubeLight(start.side()) + tubeLight(end.side())) / 2;
        double upLight = (tubeLight(start.up()) + tubeLight(end.up())) / 2;
        for (int i = 0; i < TUBE_RING_U.length; i++) {
            int next = (i + 1) % TUBE_RING_U.length;
            Vec currentA = next == 0 ? firstA : tubeRingPoint(a, start, next, radius);
            Vec currentB = next == 0 ? firstB : tubeRingPoint(b, end, next, radius);
            double light = ((TUBE_RING_U[i] + TUBE_RING_U[next]) * sideLight
                    + (TUBE_RING_V[i] + TUBE_RING_V[next]) * upLight) / 2;
            int color = tubeFaceColor(.9 + .1 * light);
            quad(out, entry, camera, previousA, currentA, currentB, previousB, color);
            if (closeStart) quad(out, entry, camera, currentA, previousA, a, a, ROUTE_BLUE);
            if (closeEnd) quad(out, entry, camera, previousB, currentB, b, b, ROUTE_BLUE);
            previousA = currentA;
            previousB = currentB;
        }
    }

    private static Vec tubeRingPoint(Vec center, TubeFrame frame, int index, double radius) {
        double u = radius * TUBE_RING_U[index], v = radius * TUBE_RING_V[index];
        Vec3 side = frame.side(), up = frame.up();
        return new Vec(center.x() + side.x * u + up.x * v, center.y() + side.y * u + up.y * v,
                center.z() + side.z * u + up.z * v);
    }

    private static double tubeLight(Vec3 normal) {
        return normal.x * .32 + normal.y * .82 - normal.z * .47;
    }

    private static int tubeFaceColor(double light) {
        return 0xff000000 | (int) ((ROUTE_BLUE >> 16 & 255) * light) << 16
                | (int) ((ROUTE_BLUE >> 8 & 255) * light) << 8 | (int) ((ROUTE_BLUE & 255) * light);
    }

    private static void drawTubeArrow(VertexConsumer out, PoseStack.Pose entry, Vec3 camera, Vec center,
                                    Vec3 forward, Vec3 side) {
        Vec tip = tubeOffset(center, forward, .16);
        Vec inside = tubeOffset(tip, forward, -.065);
        Vec rear = tubeOffset(center, forward, -.14);
        quad(out, entry, camera, tip, tubeOffset(rear, side, .1), tubeOffset(rear, side, .058), inside, ARROW_BLUE);
        quad(out, entry, camera, tip, inside, tubeOffset(rear, side, -.058), tubeOffset(rear, side, -.1), ARROW_BLUE);
    }

    private static Vec tubeOffset(Vec point, Vec3 offset, double amount) {
        return new Vec(point.x() + offset.x * amount, point.y() + offset.y * amount, point.z() + offset.z * amount);
    }

    private static double projectOntoRoute(Vec3 player, List<Vec> path) {
        double best = Double.POSITIVE_INFINITY, projected = 0, walked = 0;
        for (int i = 1; i < Math.min(path.size(), 5); i++) {
            Vec a = path.get(i - 1), b = path.get(i);
            double x = b.x() - a.x(), y = b.y() - a.y(), z = b.z() - a.z();
            double lengthSquared = square(x) + square(y) + square(z);
            if (lengthSquared < 1e-6) continue;
            double t = Math.clamp(((player.x - a.x()) * x + (player.y - a.y()) * y + (player.z - a.z()) * z) / lengthSquared, 0, 1);
            Vec point = interpolate(a, b, t);
            double distance = player.distanceToSqr(point.x(), point.y(), point.z());
            double length = Math.sqrt(lengthSquared);
            if (distance < best) {
                best = distance;
                projected = walked + t * length;
            }
            walked += length;
        }
        return projected;
    }

    private static void renderBoxFill(VertexConsumer out, PoseStack.Pose entry, Vec3 camera,
                                      int x, int y, int z, int height, double padding, int color) {
        double minX = x - padding, minY = y - padding, minZ = z - padding;
        double maxX = x + 1.0 + padding, maxY = y + (double) height + padding, maxZ = z + 1.0 + padding;
        Vec a = new Vec(minX, minY, minZ), b = new Vec(maxX, minY, minZ);
        Vec c = new Vec(maxX, minY, maxZ), d = new Vec(minX, minY, maxZ);
        Vec at = new Vec(minX, maxY, minZ), bt = new Vec(maxX, maxY, minZ);
        Vec ct = new Vec(maxX, maxY, maxZ), dt = new Vec(minX, maxY, maxZ);
        // Only submit the exterior faces visible from this direction to avoid compounding the fill opacity.
        if (camera.x < minX) quad(out, entry, camera, a, d, dt, at, color);
        if (camera.x > maxX) quad(out, entry, camera, b, c, ct, bt, color);
        if (camera.z < minZ) quad(out, entry, camera, a, b, bt, at, color);
        if (camera.z > maxZ) quad(out, entry, camera, d, c, ct, dt, color);
        if (camera.y > maxY) quad(out, entry, camera, at, bt, ct, dt, color);
        if (camera.y < minY) quad(out, entry, camera, a, b, c, d, color);
    }

    private static void quad(VertexConsumer out, PoseStack.Pose entry, Vec3 camera,
                             Vec a, Vec b, Vec c, Vec d, int color) {
        for (Vec point : new Vec[]{a, b, c, d}) {
            out.addVertex(entry, (float) (point.x() - camera.x), (float) (point.y() - camera.y),
                    (float) (point.z() - camera.z)).setColor(color);
        }
    }

    private static int actionBoxColor(Action action) {
        return switch (action.type()) {
            case BREAK -> BREAK_RED;
            case PLACE, OPEN_DOOR -> PLACE_YELLOW;
            default -> 0;
        };
    }

    static int actionBoxHeight(ClientLevel world, Action action) {
        if (action.type() != ActionType.OPEN_DOOR) return 1;
        Block block = closedOpeningBlock(world, action);
        if (block == null) return 0;
        return block instanceof DoorBlock ? 2 : 1;
    }

    private static boolean actionInRange(Action action, Vec3 camera) {
        return camera.distanceToSqr(action.x() + .5, action.y() + .5, action.z() + .5) <= 64 * 64;
    }

    private static void submitOutline(SubmitNodeCollector submits, PoseStack matrices, Vec3 camera,
                                      VoxelShape shape, int x, int y, int z, RenderType layer, int color, float width) {
        matrices.pushPose();
        matrices.translate(x - camera.x, y - camera.y, z - camera.z);
        NavigationShapeOutline.submit(submits, matrices, shape, layer, color, width);
        matrices.popPose();
    }

    private static void renderOccludedBreaks(SubmitNodeCollector submits, PoseStack matrices, CameraRenderState view,
                                             NavigationController route, Font font, List<Action> actions) {
        if (actions.size() < 2) return;
        Vec3 camera = view.pos;
        List<Action> breaks = actions.stream()
                .filter(action -> action.type() == ActionType.BREAK && actionInRange(action, camera)).toList();
        if (breaks.size() < 2) return;

        var columns = new HashMap<Long, Integer>();
        for (Action action : breaks) {
            submitOutline(submits, matrices, camera, ACTION_BOX, action.x(), action.y(), action.z(),
                    NavigationRenderTypes.OCCLUDED_BREAK_LINES, (BREAK_RED & 0xffffff) | 0x78000000, 1.1f);
            columns.merge(BlockPos.asLong(action.x(), 0, action.z()), 1, Integer::sum);
        }
        for (Action action : breaks) {
            Integer count = columns.remove(BlockPos.asLong(action.x(), 0, action.z()));
            if (count == null || count < 2) continue;
            // Targets in one column can align exactly in the view even when all their outlines are drawn.
            Vec position = breakMarker(action, route.actionApproach(action), camera);
            float iconSize = actionIconSize(camera.distanceToSqr(position.x(), position.y(), position.z()));
            matrices.pushPose();
            matrices.translate(position.x() - camera.x, position.y() - camera.y, position.z() - camera.z);
            matrices.mulPose(new Matrix4f().rotation(view.orientation));
            matrices.translate(.55f * iconSize, 0, 0);
            float scale = iconSize / 11;
            matrices.scale(scale, -scale, scale);
            submits.submitText(matrices, 1, -font.lineHeight / 2f, Component.literal("×" + count).getVisualOrderText(),
                    true, Font.DisplayMode.SEE_THROUGH, LightCoordsUtil.FULL_BRIGHT, 0xffffc5c4, 0xc0200d0d, 0);
            matrices.popPose();
        }
    }

    private static void renderActionIcon(Minecraft client, SubmitNodeCollector submits, PoseStack matrices, CameraRenderState view,
                                         NavigationController route, Action action) {
        Block door = action.type() == ActionType.OPEN_DOOR ? closedOpeningBlock(client.level, action) : null;
        if (action.type() == ActionType.OPEN_DOOR && door == null) return;
        boolean trapdoor = door instanceof TrapDoorBlock;
        boolean gate = door instanceof FenceGateBlock;
        Identifier icon = switch (action.type()) {
            case BREAK -> PICKAXE_ICON;
            case PLACE -> STONE_ICON;
            case OPEN_DOOR -> doorIcon(client, door, trapdoor);
            case WATER_BUCKET -> WATER_BUCKET_ICON;
            case SAFE_DROP -> HEART_ICON;
            case RISKY_DROP -> DAMAGE_ICON;
            case WATER_LANDING -> null;
        };
        if (icon == null) return;
        Vec3 camera = view.pos;
        Vec approach = route.actionApproach(action);
        Vec position = switch (action.type()) {
            case BREAK -> breakMarker(action, approach, camera);
            case PLACE -> new Vec(action.x() + .5, action.y()
                    + (sameActionColumn(action, approach) ? .55 : 1.85), action.z() + .5);
            case OPEN_DOOR -> doorMarker(action, camera, trapdoor, gate);
            case WATER_BUCKET, SAFE_DROP, RISKY_DROP -> new Vec(approach.x(), approach.y() + .55, approach.z());
            case WATER_LANDING -> null;
        };
        double distance = camera.distanceToSqr(position.x(), position.y(), position.z());
        if (distance > 64 * 64) return;
        float size = actionIconSize(distance);

        matrices.pushPose();
        matrices.translate(position.x() - camera.x, position.y() - camera.y, position.z() - camera.z);
        matrices.mulPose(new Matrix4f().rotation(view.orientation));
        if (action.type() == ActionType.SAFE_DROP) {
            boolean vertical = sameActionColumn(action, approach);
            float separation = (vertical ? .92f : .55f) * size;
            float iconSize = vertical ? .68f * size : size;
            billboard(submits, matrices, icon, -separation, iconSize);
            billboard(submits, matrices, BARRIER_ICON, separation, iconSize);
        } else if ((action.type() == ActionType.WATER_BUCKET || action.type() == ActionType.RISKY_DROP)
                && sameActionColumn(action, approach)) {
            billboard(submits, matrices, icon, .8f * size, .8f * size);
        } else {
            billboard(submits, matrices, icon, 0, size);
        }
        if (door != null) {
            Font font = client.font;
            String label = gate ? "울타리문 열기" : "문 열기";
            float scale = size / 12;
            matrices.scale(scale, -scale, scale);
            submits.submitText(matrices, -font.width(label) / 2f, 8, Component.literal(label).getVisualOrderText(),
                    true, Font.DisplayMode.NORMAL, LightCoordsUtil.FULL_BRIGHT, 0xffffead5, 0xc029190e, 0);
        }
        matrices.popPose();
    }

    private static Block closedOpeningBlock(ClientLevel world, Action action) {
        var state = world.getBlockState(new BlockPos(action.x(), action.y(), action.z()));
        Block block = state.getBlock();
        if (!(block instanceof DoorBlock || block instanceof TrapDoorBlock || block instanceof FenceGateBlock)) return null;
        return state.getValue(BlockStateProperties.OPEN) ? null : block;
    }

    private static Identifier doorIcon(Minecraft client, Block block, boolean trapdoor) {
        Identifier id = BuiltInRegistries.ITEM.getKey(block.asItem());
        // Waxed copper and unwaxed copper share their visible texture.
        String path = id.getPath();
        if (path.startsWith("waxed_")) path = path.substring("waxed_".length());
        Identifier texture = Identifier.fromNamespaceAndPath(id.getNamespace(), (trapdoor ? "textures/block/" : "textures/item/") + path + ".png");
        if (client.getResourceManager().getResource(texture).isPresent()) return texture;
        return trapdoor ? OAK_TRAPDOOR_ICON : OAK_DOOR_ICON;
    }

    private static Vec doorMarker(Action action, Vec3 camera, boolean trapdoor, boolean gate) {
        double x = action.x() + .5, y = action.y() + (trapdoor ? .5 : gate ? .8 : 1.1), z = action.z() + .5;
        double dx = camera.x - x, dy = camera.y - y, dz = camera.z - z;
        double horizontal = Math.max(Math.abs(dx), Math.abs(dz));
        if (horizontal < .001 || trapdoor && Math.abs(dy) > horizontal) {
            return new Vec(x, y + Math.copySign(.65, dy), z);
        }
        double shift = .65 / horizontal;
        return new Vec(x + dx * shift, y, z + dz * shift);
    }

    private static float actionIconSize(double distanceSquared) {
        double meters = Math.sqrt(distanceSquared);
        return (float) Math.min(Math.clamp(meters * .45, .12, .60), .30 + meters * .012);
    }

    private static Vec breakMarker(Action action, Vec approach, Vec3 camera) {
        double x = action.x() + .5, y = action.y() + .5, z = action.z() + .5;
        if (sameActionColumn(action, approach)) {
            if (Math.abs(approach.y() - (action.y() + 1.0)) < .001) return new Vec(x, y + .68, z);
            if (action.y() >= approach.y() + 1.8) return new Vec(x, y - .68, z);
        }
        double dx = camera.x - x, dz = camera.z - z;
        double majorAxis = Math.max(Math.abs(dx), Math.abs(dz));
        if (majorAxis < .001) return new Vec(x, y + Math.copySign(.68, camera.y - y), z);
        double shift = .68 / majorAxis;
        return new Vec(x + dx * shift, y, z + dz * shift);
    }

    private static boolean sameActionColumn(Action action, Vec approach) {
        return Math.floor(approach.x()) == action.x() && Math.floor(approach.z()) == action.z();
    }

    private static void billboard(SubmitNodeCollector submits, PoseStack matrices, Identifier icon, float x, float size) {
        submits.submitCustomGeometry(matrices, RenderTypes.entityCutout(icon, false), (entry, vertices) -> {
            float half = size / 2;
            iconVertex(vertices, entry, x - half, -half, 0, 1);
            iconVertex(vertices, entry, x + half, -half, 1, 1);
            iconVertex(vertices, entry, x + half, half, 1, 0);
            iconVertex(vertices, entry, x - half, half, 0, 0);
        });
    }

    private static void iconVertex(VertexConsumer vertices, PoseStack.Pose entry, float x, float y, float u, float v) {
        vertices.addVertex(entry, x, y, 0).setColor(0xffffffff).setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(LightCoordsUtil.FULL_BRIGHT).setNormal(entry, 0, 0, 1);
    }

    private static void renderGoalName(GuiGraphicsExtractor context, Font font, String name, long meters,
                                       Vec3 projected, ScreenRectangle notices) {
        int width = context.guiWidth();
        int height = context.guiHeight();
        int maxLineWidth = Math.min(GOAL_NAME_MAX_WIDTH, width - 2 * (GOAL_NAME_MARGIN + GOAL_NAME_PADDING));
        if (maxLineWidth < font.lineHeight || !Double.isFinite(projected.x) || !Double.isFinite(projected.y)) return;
        List<FormattedCharSequence> lines = font.split(Component.literal(name), maxLineWidth);
        String distance = String.format(Locale.ROOT, "%,d m", meters);
        int labelWidth = Math.max(font.width(distance), lines.stream().mapToInt(font::width).max().orElse(0))
                + 2 * GOAL_NAME_PADDING;
        int lineHeight = font.lineHeight + 1;
        int labelHeight = (lines.size() + 1) * lineHeight - 1 + 2 * GOAL_NAME_PADDING;
        if (lines.isEmpty() || labelHeight > height - 2 * GOAL_NAME_MARGIN
                || labelWidth > width - 2 * GOAL_NAME_MARGIN) return;
        double left = (projected.x + 1) * width / 2 - labelWidth / 2.0;
        double top = (1 - projected.y) * height / 2 - labelHeight;
        if (left >= width || left + labelWidth <= 0 || top >= height || top + labelHeight <= 0) return;
        int x = (int) Math.round(Math.clamp(left, GOAL_NAME_MARGIN, width - GOAL_NAME_MARGIN - labelWidth));
        int y = (int) Math.round(Math.clamp(top, GOAL_NAME_MARGIN, height - GOAL_NAME_MARGIN - labelHeight));
        if (notices.width() > 0 && new ScreenRectangle(x, y, labelWidth, labelHeight).overlaps(notices)) {
            int beside = notices.left() - GOAL_NAME_MARGIN - labelWidth;
            int below = notices.bottom() + GOAL_NAME_MARGIN;
            if (beside >= GOAL_NAME_MARGIN) x = beside;
            else if (below + labelHeight <= height - GOAL_NAME_MARGIN) y = below;
        }
        context.fill(x, y, x + labelWidth, y + labelHeight, 0xb0183025);
        int lineY = y + GOAL_NAME_PADDING;
        for (FormattedCharSequence line : lines) {
            context.text(font, line, x + (labelWidth - font.width(line)) / 2, lineY, 0xffecfff2);
            lineY += lineHeight;
        }
        context.text(font, distance, x + (labelWidth - font.width(distance)) / 2, lineY, 0xffa5dfba);
    }

    private static void renderExploration(VertexConsumer lines, PoseStack.Pose entry, Vec3 camera,
                                          List<List<Vec>> paths, double seconds, boolean flight) {
        if (paths.isEmpty()) return;
        for (int branch = 0; branch < paths.size(); branch++) {
            boolean current = branch == paths.size() - 1;
            List<Vec> points = flight ? paths.get(branch) : bevelSteps(paths.get(branch));
            for (int i = 1; i < points.size(); i++) {
                Vec a = points.get(i - 1), b = points.get(i);
                if (camera.distanceToSqr(a.x(), a.y(), a.z()) > 64 * 64
                        && camera.distanceToSqr(b.x(), b.y(), b.z()) > 64 * 64) continue;
                double pulse = .5 + .5 * Math.sin(seconds * 14 - i * .55);
                int alpha = current ? (int) (137 + 96 * pulse) : 70;
                int color = alpha << 24 | (current ? 0xc5a5ff : 0x8babff);
                double lift = current ? .15 : .11;
                line(lines, entry, camera, new Vec(a.x(), a.y() + lift, a.z()), new Vec(b.x(), b.y() + lift, b.z()),
                        color, current ? 2.0f : 1.25f);
            }
        }
    }

    private static Vec interpolate(Vec a, Vec b, double t) {
        return new Vec(a.x() + (b.x() - a.x()) * t, a.y() + (b.y() - a.y()) * t, a.z() + (b.z() - a.z()) * t);
    }

    private static double square(double value) {
        return value * value;
    }

    private static double positiveModulo(double value, double divisor) {
        return value - Math.floor(value / divisor) * divisor;
    }

    private static void line(VertexConsumer lines, PoseStack.Pose entry, Vec3 camera, Vec a, Vec b,
                             int color, float width) {
        float dx = (float) (b.x() - a.x()), dy = (float) (b.y() - a.y()), dz = (float) (b.z() - a.z());
        float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (length < .0001f) return;
        vertex(lines, entry, camera, a, dx / length, dy / length, dz / length, color, width);
        vertex(lines, entry, camera, b, dx / length, dy / length, dz / length, color, width);
    }

    private static void vertex(VertexConsumer lines, PoseStack.Pose entry, Vec3 camera, Vec point,
                               float nx, float ny, float nz, int color, float width) {
        lines.addVertex(entry, (float) (point.x() - camera.x), (float) (point.y() - camera.y + .055),
                        (float) (point.z() - camera.z))
                .setColor(color).setNormal(entry, nx, ny, nz).setLineWidth(width);
    }
}
