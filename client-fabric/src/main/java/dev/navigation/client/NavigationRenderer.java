package dev.navigation.client;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.navigation.path.Pathfinder.Action;
import dev.navigation.path.Pathfinder.ActionType;
import dev.navigation.path.Pathfinder.Vec;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gl.UniformType;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.ScreenRect;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.RenderSetup;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.render.VertexRendering;
import net.minecraft.client.util.BufferAllocator;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import org.slf4j.LoggerFactory;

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
    private static final VoxelShape GOAL_BOX = VoxelShapes.cuboid(0, 0, 0, 1, 2, 1);
    private static final VoxelShape ACTION_BOX = VoxelShapes.cuboid(-ACTION_BOX_PADDING, -ACTION_BOX_PADDING,
            -ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING);
    private static final VoxelShape TALL_ACTION_BOX = VoxelShapes.cuboid(-ACTION_BOX_PADDING, -ACTION_BOX_PADDING,
            -ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING, 2 + ACTION_BOX_PADDING, 1 + ACTION_BOX_PADDING);
    private static final Identifier PICKAXE_ICON = Identifier.ofVanilla("textures/item/iron_pickaxe.png");
    private static final Identifier STONE_ICON = Identifier.ofVanilla("textures/block/stone.png");
    private static final Identifier WATER_BUCKET_ICON = Identifier.ofVanilla("textures/item/water_bucket.png");
    private static final Identifier HEART_ICON = Identifier.ofVanilla("textures/gui/sprites/hud/heart/full.png");
    private static final Identifier BARRIER_ICON = Identifier.ofVanilla("textures/item/barrier.png");
    private static final Identifier DAMAGE_ICON = Identifier.ofVanilla("textures/mob_effect/instant_damage.png");
    private static final Identifier OAK_DOOR_ICON = Identifier.ofVanilla("textures/item/oak_door.png");
    private static final Identifier OAK_TRAPDOOR_ICON = Identifier.ofVanilla("textures/block/oak_trapdoor.png");
    private static final double WALK_RADIUS = .25;
    private static final double WALK_LIFT = WALK_RADIUS + .063;
    private static final double FLIGHT_RADIUS = .16;
    private static final double FLIGHT_LIFT = .22;
    private static final int TUBE_SIDES = 24;
    private static final double[] TUBE_RING_U = new double[TUBE_SIDES];
    private static final double[] TUBE_RING_V = new double[TUBE_SIDES];
    private static final double CONE_SPACING = 5;
    private static final double CONE_GAP = .055;
    private static final double MAX_STEP_DRAW_RUN = .28;
    private static final double MIN_RUN = 1e-4;
    private static final int GOAL_NAME_MAX_WIDTH = 160;
    private static final int GOAL_NAME_MARGIN = 4;
    private static final int GOAL_NAME_PADDING = 3;
    private static final RenderLayer ROUTE_SURFACES = createSurfaces("route_surfaces", false);
    private static final RenderLayer MARKER_SURFACES = createSurfaces("marker_surfaces", true);
    private static final RenderLayer OCCLUDED_BREAK_LINES = RenderLayer.of("navigation_occluded_break_lines",
            RenderSetup.builder(RenderPipeline.builder(RenderPipelines.RENDERTYPE_LINES_SNIPPET)
                    .withLocation(Identifier.of("navigation", "pipeline/occluded_break_lines"))
                    .withDepthTestFunction(DepthTestFunction.GREATER_DEPTH_TEST)
                    .withDepthWrite(false)
                    .build()).build());
    private static final BufferAllocator MESH_ALLOCATOR = new BufferAllocator(16_384);
    private static final VertexConsumerProvider.Immediate MESHES = VertexConsumerProvider.immediate(MESH_ALLOCATOR);

    static {
        for (int i = 0; i < TUBE_SIDES; i++) {
            double angle = i * Math.TAU / TUBE_SIDES;
            TUBE_RING_U[i] = Math.cos(angle);
            TUBE_RING_V[i] = Math.sin(angle);
        }
    }

    private NavigationRenderer() {}

    private static RenderLayer createSurfaces(String name, boolean translucent) {
        boolean iris = FabricLoader.getInstance().isModLoaded("iris");
        if (translucent && !iris) return RenderLayers.debugQuads();
        var builder = RenderPipeline.builder()
                .withLocation(Identifier.of("navigation", "pipeline/" + name))
                .withVertexShader("core/position_color")
                .withFragmentShader("core/position_color")
                .withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withDepthWrite(!translucent)
                .withCull(false)
                .withVertexFormat(VertexFormats.POSITION_COLOR, VertexFormat.DrawMode.QUADS);
        if (translucent) builder.withBlend(BlendFunction.TRANSLUCENT);
        var pipeline = builder.build();
        if (iris) {
            try {
                // Iris omits vanilla debug quads from its shader mappings.
                var api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                var program = Class.forName("net.irisshaders.iris.api.v0.IrisProgram");
                var instance = api.getMethod("getInstance").invoke(null);
                api.getMethod("assignPipeline", RenderPipeline.class, program)
                        .invoke(instance, pipeline, program.getField("BASIC").get(null));
            } catch (ReflectiveOperationException | LinkageError e) {
                LoggerFactory.getLogger(NavigationRenderer.class).debug("Could not register Navigation's pipeline with Iris", e);
                return RenderLayers.debugQuads();
            }
        }
        var setup = RenderSetup.builder(pipeline);
        if (translucent) setup.translucent();
        return RenderLayer.of("navigation_" + name, setup.build());
    }

    static void close() {
        MESH_ALLOCATOR.close();
    }

    static void renderMeshes(WorldRenderContext context, NavigationController route) {
        var client = MinecraftClient.getInstance();
        MatrixStack matrices = context.matrices();
        if (client.world == null || matrices == null) return;
        var destination = route.destination();
        boolean active = destination != null && client.world == route.activeWorld();
        List<List<Vec>> exploration = client.world == route.explorationWorld() ? route.explorationPaths() : List.of();
        if (!active && exploration.isEmpty()) return;
        Camera view = client.gameRenderer.getCamera();
        Vec3d camera = view.getCameraPos();
        MatrixStack.Entry entry = matrices.peek();
        double seconds = (System.nanoTime() / 1_000_000 % 120_000) / 1000.0;
        if (active) {
            double goalDistance = camera.squaredDistanceTo(destination.x() + .5, destination.y() + 1, destination.z() + .5);
            List<Action> actions = route.nextActions();
            Vec3d player = client.player == null ? camera : new Vec3d(client.player.getX(), client.player.getY(), client.player.getZ());
            renderTubeRoute(MESHES.getBuffer(ROUTE_SURFACES), entry, camera, player, route.remainingPath(), seconds,
                    route.flightRoute());
            VertexConsumer surfaces = MESHES.getBuffer(MARKER_SURFACES);
            if (goalDistance < 96 * 96) {
                int alpha = (int) Math.round(255 * (.25 + .15 * Math.sin(seconds * 3)));
                renderBoxFill(surfaces, entry, camera, destination.x(), destination.y(), destination.z(), 2, 0,
                        alpha << 24 | 0x46e68c);
            }
            for (Action action : actions) {
                int color = actionBoxColor(action);
                if (color == 0 || !actionInRange(action, camera)) continue;
                int height = actionBoxHeight(client.world, action);
                if (height == 0) continue;
                renderBoxFill(surfaces, entry, camera, action.x(), action.y(), action.z(), height, ACTION_BOX_PADDING,
                        (color & 0xffffff) | 0x33000000);
            }
            VertexConsumer lines = MESHES.getBuffer(RenderLayers.lines());
            if (goalDistance < 96 * 96) {
                VertexRendering.drawOutline(matrices, lines, GOAL_BOX, destination.x() - camera.x,
                        destination.y() - camera.y, destination.z() - camera.z, GOAL_GREEN, 1.6f);
            }
            if (route.debug()) {
                for (Vec node : route.debugNodes()) {
                    if (camera.squaredDistanceTo(node.x(), node.y(), node.z()) < 48 * 48) {
                        line(lines, entry, camera, node,
                                new Vec(node.x(), node.y() + .20, node.z()), 0xff6aa4ff, 1.2f);
                    }
                }
            }
            for (Action action : actions) {
                int color = actionBoxColor(action);
                if (color == 0 || !actionInRange(action, camera)) continue;
                int height = actionBoxHeight(client.world, action);
                if (height == 0) continue;
                var shape = height == 2 ? TALL_ACTION_BOX : ACTION_BOX;
                drawActionOutline(lines, matrices, camera, action, shape, color, 2.2f);
            }
            renderOccludedBreaks(matrices, view, route, client.textRenderer, actions);
            for (Action action : actions) renderActionIcon(client, matrices, view, route, action);
        }
        renderExploration(MESHES, entry, camera, exploration, seconds, route.flightRoute());
        MESHES.draw();
    }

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

    static void renderName(DrawContext context, NavigationController route, ScreenRect notices) {
        var client = MinecraftClient.getInstance();
        var destination = route.destination();
        if (destination == null || client.player == null || client.world != route.activeWorld()) return;
        var camera = client.gameRenderer.getCamera();
        var goal = new Vec3d(destination.x() + .5, destination.y(), destination.z() + .5);
        Vec3d anchor = goal.add(0, 2.23, 0);
        if (anchor.subtract(camera.getCameraPos()).dotProduct(new Vec3d(camera.getHorizontalPlane())) <= .05) return;
        Vec3d screen = client.gameRenderer.project(anchor);
        long meters = Math.round(goal.distanceTo(client.player.getEntityPos()));
        renderGoalName(context, client.textRenderer, destination.name(), meters, screen, notices);
    }

    private static void renderTubeRoute(VertexConsumer surfaces, MatrixStack.Entry entry, Vec3d camera,
                                          Vec3d player, List<Vec> rawPath, double seconds, boolean flight) {
        List<Vec> path = flight ? rawPath : bevelSteps(rawPath);
        if (path.size() < 2) return;
        double radius = flight ? FLIGHT_RADIUS : WALK_RADIUS;
        double lift = flight ? FLIGHT_LIFT : WALK_LIFT;
        double travelled = 0;
        double routeLength = 0;
        for (int i = 1; i < path.size(); i++) routeLength += tubeDelta(path.get(i - 1), path.get(i)).length();
        double playerDistance = projectOntoRoute(player, path);
        double remaining = Math.max(0, routeLength - playerDistance);
        double coneHalfLength = Math.min(.24, remaining * .27);
        double coneRadius = Math.min(flight ? .12 : .15, remaining * .33);
        double lastCone = routeLength - coneHalfLength;
        double travel = Math.min(CONE_SPACING, remaining - 2 * coneHalfLength);
        double nextCone = playerDistance + coneHalfLength + positiveModulo(seconds, 1) * travel;
        TubeFrame start = null;
        for (int i = 1; i < path.size(); i++) {
            Vec a = path.get(i - 1), b = path.get(i);
            Vec3d delta = tubeDelta(a, b);
            double length = delta.length();
            if (length < MIN_RUN) continue;
            Vec3d forward = delta.multiply(1 / length);
            if (start == null) start = tubeFrame(forward, null);
            Vec3d tangent = forward;
            if (i + 1 < path.size()) {
                Vec3d next = tubeDelta(b, path.get(i + 1));
                Vec3d joint = forward.add(next.normalize());
                if (joint.lengthSquared() >= MIN_RUN * MIN_RUN) tangent = joint.normalize();
            }
            TubeFrame end = tubeFrame(tangent, start);
            Vec liftedA = new Vec(a.x(), a.y() + lift, a.z());
            Vec3d toCamera = new Vec3d(camera.x - liftedA.x(), camera.y - liftedA.y(), camera.z - liftedA.z());
            double projection = toCamera.dotProduct(forward);
            Vec3d radial = toCamera.subtract(forward.multiply(projection));
            double available = 64 * 64 - radial.lengthSquared();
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
                    if (nextCone < firstVisible) {
                        nextCone += Math.ceil((firstVisible - nextCone) / CONE_SPACING) * CONE_SPACING;
                    }
                    while (coneHalfLength >= MIN_RUN && nextCone < travelled + visibleEnd && nextCone <= lastCone) {
                        double offset = nextCone - travelled;
                        TubeFrame frame = start.interpolate(end, offset / length);
                        Vec center = tubeOffset(tubeOffset(liftedA, forward, offset), frame.up().normalize(),
                                -(radius + coneRadius + CONE_GAP));
                        drawDirectionCone(surfaces, entry, camera, center, frame, coneHalfLength, coneRadius);
                        nextCone += CONE_SPACING;
                    }
                }
            }
            travelled += length;
            // Reuse the same oriented ring for the next segment so corners have no gap.
            start = end;
        }
    }

    private record TubeFrame(Vec3d side, Vec3d up) {
        TubeFrame interpolate(TubeFrame other, double t) {
            if (t == 0) return this;
            if (t == 1) return other;
            return new TubeFrame(side.lerp(other.side, t), up.lerp(other.up, t));
        }
    }

    private static Vec3d tubeDelta(Vec from, Vec to) {
        return new Vec3d(to.x() - from.x(), to.y() - from.y(), to.z() - from.z());
    }

    private static TubeFrame tubeFrame(Vec3d forward, TubeFrame previous) {
        Vec3d axis = previous == null
                ? (Math.abs(forward.y) < .99 ? new Vec3d(-forward.z, 0, forward.x) : new Vec3d(1, 0, 0))
                : previous.side();
        Vec3d side = axis.subtract(forward.multiply(axis.dotProduct(forward)));
        if (side.lengthSquared() < MIN_RUN * MIN_RUN && previous != null) {
            Vec3d up = previous.up();
            side = up.subtract(forward.multiply(up.dotProduct(forward)));
        }
        side = side.normalize();
        return new TubeFrame(side, forward.crossProduct(side));
    }

    private static void drawTubeSegment(VertexConsumer out, MatrixStack.Entry entry, Vec3d camera, Vec a, Vec b,
                                   TubeFrame start, TubeFrame end, double radius, boolean closeStart, boolean closeEnd) {
        Vec firstA = tubeRingPoint(a, start, 0, radius), firstB = tubeRingPoint(b, end, 0, radius);
        Vec previousA = firstA, previousB = firstB;
        double startSideLight = tubeLight(start.side()), endSideLight = tubeLight(end.side());
        double startUpLight = tubeLight(start.up()), endUpLight = tubeLight(end.up());
        int previousStartColor = tubeFaceColor(.9 + .1 * startSideLight);
        int previousEndColor = tubeFaceColor(.9 + .1 * endSideLight);
        for (int i = 0; i < TUBE_RING_U.length; i++) {
            int next = (i + 1) % TUBE_RING_U.length;
            Vec currentA = next == 0 ? firstA : tubeRingPoint(a, start, next, radius);
            Vec currentB = next == 0 ? firstB : tubeRingPoint(b, end, next, radius);
            double u = TUBE_RING_U[next], v = TUBE_RING_V[next];
            int currentStartColor = tubeFaceColor(.9 + .1 * (u * startSideLight + v * startUpLight));
            int currentEndColor = tubeFaceColor(.9 + .1 * (u * endSideLight + v * endUpLight));
            vertex(out, entry, camera, previousA, previousStartColor);
            vertex(out, entry, camera, currentA, currentStartColor);
            vertex(out, entry, camera, currentB, currentEndColor);
            vertex(out, entry, camera, previousB, previousEndColor);
            if (closeStart) quad(out, entry, camera, currentA, previousA, a, a, ROUTE_BLUE);
            if (closeEnd) quad(out, entry, camera, previousB, currentB, b, b, ROUTE_BLUE);
            previousA = currentA;
            previousB = currentB;
            previousStartColor = currentStartColor;
            previousEndColor = currentEndColor;
        }
    }

    private static Vec tubeRingPoint(Vec center, TubeFrame frame, int index, double radius) {
        double u = radius * TUBE_RING_U[index], v = radius * TUBE_RING_V[index];
        Vec3d side = frame.side(), up = frame.up();
        return new Vec(center.x() + side.x * u + up.x * v, center.y() + side.y * u + up.y * v,
                center.z() + side.z * u + up.z * v);
    }

    private static double tubeLight(Vec3d normal) {
        return normal.x * .32 + normal.y * .82 - normal.z * .47;
    }

    private static int tubeFaceColor(double light) {
        return shade(ROUTE_BLUE, light);
    }

    private static int shade(int color, double light) {
        return 0xff000000 | (int) ((color >> 16 & 255) * light) << 16
                | (int) ((color >> 8 & 255) * light) << 8 | (int) ((color & 255) * light);
    }

    private static void drawDirectionCone(VertexConsumer out, MatrixStack.Entry entry, Vec3d camera, Vec center,
                                          TubeFrame frame, double halfLength, double radius) {
        Vec3d axis = frame.side().crossProduct(frame.up()).normalize();
        Vec3d side = frame.side().normalize();
        TubeFrame ring = new TubeFrame(side, axis.crossProduct(side));
        Vec base = tubeOffset(center, axis, -halfLength);
        Vec tip = tubeOffset(center, axis, halfLength);
        Vec first = tubeRingPoint(base, ring, 0, radius);
        Vec previous = first;
        double sideLight = tubeLight(ring.side()), upLight = tubeLight(ring.up());
        int previousColor = shade(ARROW_BLUE, .94 + .2 * sideLight);
        int tipColor = shade(ARROW_BLUE, 1.08);
        for (int i = 2; i <= TUBE_SIDES; i += 2) {
            int next = i % TUBE_SIDES;
            Vec point = next == 0 ? first : tubeRingPoint(base, ring, next, radius);
            int color = shade(ARROW_BLUE, .94 + .2 * (TUBE_RING_U[next] * sideLight + TUBE_RING_V[next] * upLight));
            vertex(out, entry, camera, previous, previousColor);
            vertex(out, entry, camera, point, color);
            vertex(out, entry, camera, tip, tipColor);
            vertex(out, entry, camera, tip, tipColor);
            quad(out, entry, camera, point, previous, base, base, ARROW_BLUE);
            previous = point;
            previousColor = color;
        }
    }

    private static Vec tubeOffset(Vec point, Vec3d offset, double amount) {
        return new Vec(point.x() + offset.x * amount, point.y() + offset.y * amount, point.z() + offset.z * amount);
    }

    private static double projectOntoRoute(Vec3d player, List<Vec> path) {
        double best = Double.POSITIVE_INFINITY, projected = 0, walked = 0;
        for (int i = 1; i < Math.min(path.size(), 5); i++) {
            Vec a = path.get(i - 1), b = path.get(i);
            double x = b.x() - a.x(), y = b.y() - a.y(), z = b.z() - a.z();
            double lengthSquared = square(x) + square(y) + square(z);
            if (lengthSquared < 1e-6) continue;
            double t = Math.clamp(((player.x - a.x()) * x + (player.y - a.y()) * y + (player.z - a.z()) * z) / lengthSquared, 0, 1);
            Vec point = interpolate(a, b, t);
            double distance = player.squaredDistanceTo(point.x(), point.y(), point.z());
            double length = Math.sqrt(lengthSquared);
            if (distance < best) {
                best = distance;
                projected = walked + t * length;
            }
            walked += length;
        }
        return projected;
    }

    private static void renderBoxFill(VertexConsumer out, MatrixStack.Entry entry, Vec3d camera,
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

    private static void quad(VertexConsumer out, MatrixStack.Entry entry, Vec3d camera,
                             Vec a, Vec b, Vec c, Vec d, int color) {
        vertex(out, entry, camera, a, color);
        vertex(out, entry, camera, b, color);
        vertex(out, entry, camera, c, color);
        vertex(out, entry, camera, d, color);
    }

    private static void vertex(VertexConsumer out, MatrixStack.Entry entry, Vec3d camera, Vec point, int color) {
        out.vertex(entry, (float) (point.x() - camera.x), (float) (point.y() - camera.y),
                (float) (point.z() - camera.z)).color(color);
    }

    private static int actionBoxColor(Action action) {
        return switch (action.type()) {
            case BREAK -> BREAK_RED;
            case PLACE, OPEN_DOOR -> PLACE_YELLOW;
            default -> 0;
        };
    }

    static int actionBoxHeight(ClientWorld world, Action action) {
        if (action.type() != ActionType.OPEN_DOOR) return 1;
        Block block = closedOpeningBlock(world, action);
        if (block == null) return 0;
        return block instanceof DoorBlock ? 2 : 1;
    }

    private static boolean actionInRange(Action action, Vec3d camera) {
        return camera.squaredDistanceTo(action.x() + .5, action.y() + .5, action.z() + .5) <= 64 * 64;
    }

    private static void drawActionOutline(VertexConsumer lines, MatrixStack matrices, Vec3d camera,
                                          Action action, VoxelShape shape, int color, float width) {
        VertexRendering.drawOutline(matrices, lines, shape, action.x() - camera.x,
                action.y() - camera.y, action.z() - camera.z, color, width);
    }

    private static void renderOccludedBreaks(MatrixStack matrices, Camera view, NavigationController route,
                                             TextRenderer font, List<Action> actions) {
        if (actions.size() < 2) return;
        Vec3d camera = view.getCameraPos();
        List<Action> breaks = actions.stream()
                .filter(action -> action.type() == ActionType.BREAK && actionInRange(action, camera)).toList();
        if (breaks.size() < 2) return;

        VertexConsumer outlines = MESHES.getBuffer(OCCLUDED_BREAK_LINES);
        var columns = new HashMap<Long, Integer>();
        for (Action action : breaks) {
            drawActionOutline(outlines, matrices, camera, action, ACTION_BOX, (BREAK_RED & 0xffffff) | 0x78000000, 1.1f);
            columns.merge(BlockPos.asLong(action.x(), 0, action.z()), 1, Integer::sum);
        }
        for (Action action : breaks) {
            Integer count = columns.remove(BlockPos.asLong(action.x(), 0, action.z()));
            if (count == null || count < 2) continue;
            // Targets in one column can align exactly in the view even when all their outlines are drawn.
            Vec position = breakMarker(action, route.actionApproach(action), camera);
            float iconSize = actionIconSize(camera.squaredDistanceTo(position.x(), position.y(), position.z()));
            matrices.push();
            matrices.translate(position.x() - camera.x, position.y() - camera.y, position.z() - camera.z);
            matrices.multiply(view.getRotation());
            matrices.translate(.55f * iconSize, 0, 0);
            float scale = iconSize / 11;
            matrices.scale(scale, -scale, scale);
            font.draw("×" + count, 1, -font.fontHeight / 2f, 0xffffc5c4, true, matrices.peek().getPositionMatrix(),
                    MESHES, TextRenderer.TextLayerType.SEE_THROUGH, 0xc0200d0d, LightmapTextureManager.MAX_LIGHT_COORDINATE);
            matrices.pop();
        }
    }

    private static void renderActionIcon(MinecraftClient client, MatrixStack matrices, Camera view,
                                         NavigationController route, Action action) {
        Block door = action.type() == ActionType.OPEN_DOOR ? closedOpeningBlock(client.world, action) : null;
        if (action.type() == ActionType.OPEN_DOOR && door == null) return;
        boolean trapdoor = door instanceof TrapdoorBlock;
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
        Vec3d camera = view.getCameraPos();
        Vec approach = route.actionApproach(action);
        Vec position = switch (action.type()) {
            case BREAK -> breakMarker(action, approach, camera);
            case PLACE -> new Vec(action.x() + .5, action.y()
                    + (sameActionColumn(action, approach) ? .55 : 1.85), action.z() + .5);
            case OPEN_DOOR -> doorMarker(action, camera, trapdoor, gate);
            case WATER_BUCKET, SAFE_DROP, RISKY_DROP -> new Vec(approach.x(), approach.y() + .55, approach.z());
            case WATER_LANDING -> null;
        };
        double distance = camera.squaredDistanceTo(position.x(), position.y(), position.z());
        if (distance > 64 * 64) return;
        float size = actionIconSize(distance);

        matrices.push();
        matrices.translate(position.x() - camera.x, position.y() - camera.y, position.z() - camera.z);
        matrices.multiply(view.getRotation());
        if (action.type() == ActionType.SAFE_DROP) {
            boolean vertical = sameActionColumn(action, approach);
            float separation = (vertical ? .92f : .55f) * size;
            float iconSize = vertical ? .68f * size : size;
            billboard(matrices.peek(), icon, -separation, iconSize);
            billboard(matrices.peek(), BARRIER_ICON, separation, iconSize);
        } else if ((action.type() == ActionType.WATER_BUCKET || action.type() == ActionType.RISKY_DROP)
                && sameActionColumn(action, approach)) {
            billboard(matrices.peek(), icon, .8f * size, .8f * size);
        } else {
            billboard(matrices.peek(), icon, 0, size);
        }
        if (door != null) {
            TextRenderer font = client.textRenderer;
            String label = gate ? "울타리문 열기" : "문 열기";
            float scale = size / 12;
            matrices.scale(scale, -scale, scale);
            font.draw(label, -font.getWidth(label) / 2f, 8, 0xffffead5, true, matrices.peek().getPositionMatrix(),
                    MESHES, TextRenderer.TextLayerType.NORMAL, 0xc029190e, LightmapTextureManager.MAX_LIGHT_COORDINATE);
        }
        matrices.pop();
    }

    private static Block closedOpeningBlock(ClientWorld world, Action action) {
        var state = world.getBlockState(new BlockPos(action.x(), action.y(), action.z()));
        Block block = state.getBlock();
        if (!(block instanceof DoorBlock || block instanceof TrapdoorBlock || block instanceof FenceGateBlock)) return null;
        return state.get(Properties.OPEN) ? null : block;
    }

    private static Identifier doorIcon(MinecraftClient client, Block block, boolean trapdoor) {
        Identifier id = Registries.ITEM.getId(block.asItem());
        // Waxed copper and unwaxed copper share their visible texture.
        String path = id.getPath();
        if (path.startsWith("waxed_")) path = path.substring("waxed_".length());
        Identifier texture = Identifier.of(id.getNamespace(), (trapdoor ? "textures/block/" : "textures/item/") + path + ".png");
        if (client.getResourceManager().getResource(texture).isPresent()) return texture;
        return trapdoor ? OAK_TRAPDOOR_ICON : OAK_DOOR_ICON;
    }

    private static Vec doorMarker(Action action, Vec3d camera, boolean trapdoor, boolean gate) {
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

    private static Vec breakMarker(Action action, Vec approach, Vec3d camera) {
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

    private static void billboard(MatrixStack.Entry entry, Identifier icon, float x, float size) {
        VertexConsumer vertices = MESHES.getBuffer(RenderLayers.entityCutoutNoCull(icon, false));
        float half = size / 2;
        iconVertex(vertices, entry, x - half, -half, 0, 1);
        iconVertex(vertices, entry, x + half, -half, 1, 1);
        iconVertex(vertices, entry, x + half, half, 1, 0);
        iconVertex(vertices, entry, x - half, half, 0, 0);
    }

    private static void iconVertex(VertexConsumer vertices, MatrixStack.Entry entry, float x, float y, float u, float v) {
        vertices.vertex(entry, x, y, 0).color(0xffffffff).texture(u, v).overlay(OverlayTexture.DEFAULT_UV)
                .light(LightmapTextureManager.MAX_LIGHT_COORDINATE).normal(entry, 0, 0, 1);
    }

    private static void renderGoalName(DrawContext context, TextRenderer font, String name, long meters,
                                       Vec3d projected, ScreenRect notices) {
        int width = context.getScaledWindowWidth();
        int height = context.getScaledWindowHeight();
        int maxLineWidth = Math.min(GOAL_NAME_MAX_WIDTH, width - 2 * (GOAL_NAME_MARGIN + GOAL_NAME_PADDING));
        if (maxLineWidth < font.fontHeight || !Double.isFinite(projected.x) || !Double.isFinite(projected.y)) return;
        List<OrderedText> lines = font.wrapLines(Text.literal(name), maxLineWidth);
        String distance = String.format(Locale.ROOT, "%,d m", meters);
        int labelWidth = Math.max(font.getWidth(distance), lines.stream().mapToInt(font::getWidth).max().orElse(0))
                + 2 * GOAL_NAME_PADDING;
        int lineHeight = font.fontHeight + 1;
        int labelHeight = (lines.size() + 1) * lineHeight - 1 + 2 * GOAL_NAME_PADDING;
        if (lines.isEmpty() || labelHeight > height - 2 * GOAL_NAME_MARGIN
                || labelWidth > width - 2 * GOAL_NAME_MARGIN) return;
        double left = (projected.x + 1) * width / 2 - labelWidth / 2.0;
        double top = (1 - projected.y) * height / 2 - labelHeight;
        if (left >= width || left + labelWidth <= 0 || top >= height || top + labelHeight <= 0) return;
        int x = (int) Math.round(Math.clamp(left, GOAL_NAME_MARGIN, width - GOAL_NAME_MARGIN - labelWidth));
        int y = (int) Math.round(Math.clamp(top, GOAL_NAME_MARGIN, height - GOAL_NAME_MARGIN - labelHeight));
        if (notices.width() > 0 && new ScreenRect(x, y, labelWidth, labelHeight).overlaps(notices)) {
            int beside = notices.getLeft() - GOAL_NAME_MARGIN - labelWidth;
            int below = notices.getBottom() + GOAL_NAME_MARGIN;
            if (beside >= GOAL_NAME_MARGIN) x = beside;
            else if (below + labelHeight <= height - GOAL_NAME_MARGIN) y = below;
        }
        context.fill(x, y, x + labelWidth, y + labelHeight, 0xb0183025);
        int lineY = y + GOAL_NAME_PADDING;
        for (OrderedText line : lines) {
            context.drawTextWithShadow(font, line, x + (labelWidth - font.getWidth(line)) / 2, lineY, 0xffecfff2);
            lineY += lineHeight;
        }
        context.drawTextWithShadow(font, distance, x + (labelWidth - font.getWidth(distance)) / 2, lineY, 0xffa5dfba);
    }

    private static void renderExploration(VertexConsumerProvider buffers, MatrixStack.Entry entry, Vec3d camera,
                                          List<List<Vec>> paths, double seconds, boolean flight) {
        if (paths.isEmpty()) return;
        VertexConsumer lines = buffers.getBuffer(RenderLayers.linesTranslucent());
        for (int branch = 0; branch < paths.size(); branch++) {
            boolean current = branch == paths.size() - 1;
            List<Vec> points = flight ? paths.get(branch) : bevelSteps(paths.get(branch));
            for (int i = 1; i < points.size(); i++) {
                Vec a = points.get(i - 1), b = points.get(i);
                if (camera.squaredDistanceTo(a.x(), a.y(), a.z()) > 64 * 64
                        && camera.squaredDistanceTo(b.x(), b.y(), b.z()) > 64 * 64) continue;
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

    private static void line(VertexConsumer lines, MatrixStack.Entry entry, Vec3d camera, Vec a, Vec b,
                             int color, float width) {
        float dx = (float) (b.x() - a.x()), dy = (float) (b.y() - a.y()), dz = (float) (b.z() - a.z());
        float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (length < .0001f) return;
        vertex(lines, entry, camera, a, dx / length, dy / length, dz / length, color, width);
        vertex(lines, entry, camera, b, dx / length, dy / length, dz / length, color, width);
    }

    private static void vertex(VertexConsumer lines, MatrixStack.Entry entry, Vec3d camera, Vec point,
                               float nx, float ny, float nz, int color, float width) {
        lines.vertex(entry, (float) (point.x() - camera.x), (float) (point.y() - camera.y + .055),
                        (float) (point.z() - camera.z))
                .color(color).normal(entry, nx, ny, nz).lineWidth(width);
    }
}
