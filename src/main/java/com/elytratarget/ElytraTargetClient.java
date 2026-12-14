package com.elytratarget;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;

/** Elytra combat helper. Works only while the player is gliding. */
public class ElytraTargetClient implements ClientModInitializer {
	public static final String MOD_ID = "elytra_target";

	private static final double LEAD_STEP = 0.5;
	private static final double MAX_LEAD = 15.0;
	/** How many ticks ahead the overshoot is predicted, because gliding cannot stop at once. */
	private static final double BRAKE_TICKS = 4.0;

	/** A wall or the ground closer than this many ticks of flight makes the mod pull up. */
	private static final double AVOID_TICKS = 8.0;
	private static final float PULL_UP_PITCH = -45.0F;
	private static final int FIREWORK_PAUSE = 30;

	/** Once this much further ahead than the lead, forward mode gives up and turns back. */
	private static final double GIVE_UP = 25.0;

	private final Path configFile = FabricLoader.getInstance().getConfigDir().resolve("elytra_target.properties");
	private final Set<String> friends = new LinkedHashSet<>();
	private double lead = 3.0;
	private double range = 50.0;
	private double turnSpeed = 30.0;
	private double smoothness = 8.0;
	/** Set while the player is about to get further ahead of the target than the lead allows. */
	private boolean braking;
	private double closeRange = 6.0;
	private boolean critsOnly = true;
	private KeyMapping critKey;
	private KeyMapping pickKey;
	private KeyMapping autoFireworkKey;

	private double prediction = 2.0;
	private double fireworkDistance = 15.0;
	private boolean avoidWalls = true;
	private boolean autoFirework;
	private boolean showStatus = true;
	private int pullUpTicks;
	private int fireworkWait;
	private int statusWait;
	private int ticks;
	private KeyMapping modeKey;
	/** Look forward along the target's course when level with it or ahead, instead of turning back. */
	private boolean forwardMode = true;
	/** How far in front of the target the player is, along the target's course. */
	private double aheadOfTarget;
	/** Set while flying the same way as the target in forward mode. */
	private boolean chasing;
	private KeyMapping menuKey;
	private boolean showMarker = true;
	private float turnSide;

	private Vec3 targetVelocity = Vec3.ZERO;
	private Player velocityOwner;
	private long lastFrame;

	private KeyMapping toggleKey;
	private KeyMapping fireworkKey;
	private KeyMapping friendKey;
	private KeyMapping leadUpKey;
	private KeyMapping leadDownKey;

	private boolean enabled;
	private Player target;

	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
		toggleKey = key("toggle", GLFW.GLFW_KEY_R, category);
		fireworkKey = key("firework", GLFW.GLFW_KEY_G, category);
		friendKey = key("friend", GLFW.GLFW_KEY_J, category);
		leadUpKey = key("lead_up", GLFW.GLFW_KEY_RIGHT_BRACKET, category);
		leadDownKey = key("lead_down", GLFW.GLFW_KEY_LEFT_BRACKET, category);
		critKey = key("crits", GLFW.GLFW_KEY_K, category);
		pickKey = key("pick", GLFW.GLFW_KEY_V, category);
		autoFireworkKey = key("auto_firework", GLFW.GLFW_KEY_B, category);
		modeKey = key("mode", GLFW.GLFW_KEY_N, category);
		menuKey = key("menu", GLFW.GLFW_KEY_RIGHT_SHIFT, category);
		load();
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MOD_ID, "marker"), this::drawMarker);
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
		// the camera is turned every frame: turning it once per tick looks like shaking
		LevelRenderEvents.COLLECT_SUBMITS.register(context -> aim(Minecraft.getInstance()));
	}

	private static KeyMapping key(String name, int code, KeyMapping.Category category) {
		return KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key." + MOD_ID + "." + name, InputConstants.Type.KEYSYM, code, category));
	}

	private void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			enabled = false;
			target = null;
			return;
		}

		while (toggleKey.consumeClick()) {
			enabled = !enabled;
			target = null;
			message(player, Component.translatable(enabled ? "elytra_target.on" : "elytra_target.off"));
		}
		while (leadUpKey.consumeClick()) {
			changeLead(player, LEAD_STEP);
		}
		while (leadDownKey.consumeClick()) {
			changeLead(player, -LEAD_STEP);
		}
		while (friendKey.consumeClick()) {
			toggleFriend(mc, player);
		}
		while (critKey.consumeClick()) {
			critsOnly = !critsOnly;
			save();
			message(player, Component.translatable(critsOnly ? "elytra_target.crits_on" : "elytra_target.crits_off"));
		}
		while (fireworkKey.consumeClick()) {
			useFirework(mc, player);
		}
		while (autoFireworkKey.consumeClick()) {
			autoFirework = !autoFirework;
			save();
			message(player, Component.translatable(autoFirework
					? "elytra_target.auto_firework_on" : "elytra_target.auto_firework_off"));
		}
		while (menuKey.consumeClick()) {
			mc.gui.setScreen(menu());
		}
		while (modeKey.consumeClick()) {
			forwardMode = !forwardMode;
			save();
			message(player, Component.translatable(forwardMode ? "elytra_target.mode_forward" : "elytra_target.mode_return"));
		}
		while (pickKey.consumeClick()) {
			pickTarget(mc, player);
		}
		ticks++;
		fireworkWait = Math.max(0, fireworkWait - 1);
		statusWait = Math.max(0, statusWait - 1);
		pullUpTicks = Math.max(0, pullUpTicks - 1);

		if (!enabled || !player.isFallFlying() || !player.isAlive()) {
			target = null;
			pullUpTicks = 0;
			return;
		}
		if (mc.gui.screen() instanceof SettingsScreen) {
			return;
		}
		if (!isValid(player, target, range * 2.0)) {
			target = nearest(mc, player);
		}
		if (target == null) {
			return;
		}
		plan(player, target);
		if (avoidWalls && isCrashAhead(mc, player)) {
			pullUpTicks = 10;
		}
		if (autoFirework) {
			boostIfNeeded(mc, player, target);
		}
		attack(mc, player, target);
		if (showStatus && statusWait == 0 && ticks % 5 == 0) {
			showTarget(player, target);
		}
	}

	private static Vec3 velocity(LocalPlayer player) {
		return new Vec3(player.getX() - player.xo, player.getY() - player.yo, player.getZ() - player.zo);
	}

	private static boolean isCrashAhead(Minecraft mc, LocalPlayer player) {
		Vec3 velocity = velocity(player);
		if (velocity.length() < 0.5) {
			return false;
		}
		Vec3 from = player.position();
		ClipContext path = new ClipContext(from, from.add(velocity.scale(AVOID_TICKS)),
				ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player);
		return mc.level.clip(path).getType() != HitResult.Type.MISS;
	}

	/** Uses a rocket when the target is far ahead and the player is not catching up fast enough. */
	private void boostIfNeeded(Minecraft mc, LocalPlayer player, Player other) {
		if (fireworkWait > 0 || braking || pullUpTicks > 0 || player.distanceTo(other) < fireworkDistance) {
			return;
		}
		Vec3 toTarget = other.position().subtract(player.position()).normalize();
		if (player.getViewVector(1.0F).dot(toTarget) > 0.9 && velocity(player).dot(toTarget) < 1.2) {
			useFirework(mc, player);
		}
	}

	private void showTarget(LocalPlayer player, Player other) {
		ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
		int durability = chest.is(Items.ELYTRA) ? chest.getMaxDamage() - chest.getDamageValue() : 0;
		int rockets = player.getOffhandItem().is(Items.FIREWORK_ROCKET) ? player.getOffhandItem().getCount() : 0;
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.is(Items.FIREWORK_ROCKET)) {
				rockets += stack.getCount();
			}
		}
		player.sendOverlayMessage(Component.translatable("elytra_target.status",
				other.getScoreboardName(),
				String.valueOf(Math.round(other.getHealth() + other.getAbsorptionAmount())),
				String.valueOf(Math.round(player.distanceTo(other))),
				String.valueOf(lead),
				String.valueOf(rockets),
				String.valueOf(durability)));
	}

	private boolean isValid(LocalPlayer player, Player other, double maxDistance) {
		return other != null && other != player && other.isAlive() && !other.isRemoved()
				&& !other.isSpectator() && !other.isCreative()
				&& !friends.contains(other.getScoreboardName())
				&& player.distanceTo(other) <= maxDistance;
	}

	private Player nearest(Minecraft mc, LocalPlayer player) {
		Player best = null;
		for (Player other : mc.level.players()) {
			if (isValid(player, other, range) && player.hasLineOfSight(other)
					&& (best == null || player.distanceToSqr(other) < player.distanceToSqr(best))) {
				best = other;
			}
		}
		return best;
	}

	/** Decides, once per tick, whether to lead the target, turn back to it or keep the course. */
	private void plan(LocalPlayer player, Player other) {
		Vec3 raw = new Vec3(other.getX() - other.xo, other.getY() - other.yo, other.getZ() - other.zo);
		if (velocityOwner == other) {
			// averaged, so that network jitter does not move the aim point
			targetVelocity = targetVelocity.scale(0.7).add(raw.scale(0.3));
		} else {
			targetVelocity = raw;
			velocityOwner = other;
			braking = false;
			chasing = false;
		}

		Vec3 own = new Vec3(player.getX() - player.xo, player.getY() - player.yo, player.getZ() - player.zo);
		Vec3 fromTarget = player.position().subtract(other.position());
		double limit = Math.max(lead, 1.0);

		if (targetVelocity.length() > 0.2) {
			Vec3 direction = targetVelocity.normalize();
			double ahead = fromTarget.dot(direction);
			aheadOfTarget = ahead;
			// the target's course is followed only after really passing it: while it is still in front,
			// copying its course would mean turning away together with it
			Vec3 heading = own.length() > 0.1 ? own.normalize() : Vec3.ZERO;
			boolean inFront = other.position().subtract(player.position()).dot(heading) > 2.0;
			boolean passed = ahead > (chasing ? -2.0 : -0.5);
			chasing = forwardMode && !inFront && passed && heading.dot(direction) > (chasing ? 0.3 : 0.7)
					&& ahead < lead + GIVE_UP;
			double predicted = ahead + Math.max(own.subtract(targetVelocity).dot(direction), 0.0) * BRAKE_TICKS;
			if (predicted > limit) {
				braking = true;
			} else if (predicted < limit * 0.5) {
				braking = false;
			}
		} else {
			braking = false;
			chasing = false;
		}
	}

	/** Smoothly turns towards the target, or ahead of it by the lead distance if it is gliding. */
	private void aim(Minecraft mc) {
		long now = System.nanoTime();
		double seconds = Math.min((now - lastFrame) / 1.0e9, 0.1);
		lastFrame = now;

		LocalPlayer player = mc.player;
		Player other = target;
		if (!enabled || mc.isPaused() || player == null || other == null || other.isRemoved() || !player.isFallFlying()
				|| velocityOwner != other || mc.gui.screen() instanceof SettingsScreen) {
			return;
		}

		float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
		Vec3 eye = player.getEyePosition(partial);
		Vec3 body = other.getPosition(partial).add(0.0, other.getBbHeight() / 2.0, 0.0);
		Vec3 line = body.subtract(eye).normalize();
		// an approaching target is predicted only sideways, or the point gets behind the player too early
		Vec3 move = targetVelocity.subtract(line.scale(Math.min(0.0, targetVelocity.dot(line))));
		Vec3 point = body.add(move.scale(prediction));
		boolean close = player.distanceTo(other) < closeRange;
		boolean forward = chasing && forwardMode && targetVelocity.length() > 0.2;
		Vec3 delta;
		if (forward) {
			// keep to the target's course and slide sideways onto its line, never looking back
			Vec3 course = targetVelocity.normalize();
			Vec3 toTarget = point.subtract(eye);
			double along = toTarget.dot(course);
			Vec3 side = toTarget.subtract(course.scale(along));
			// at least as far forward as sideways: no more than 45 degrees off the course
			delta = side.add(course.scale(Math.max(along + lead, Math.max(8.0, side.length()))));
		} else {
			if (other.isFallFlying() && !braking && !close) {
				// a slow target gets a smaller lead, so the point does not jump around it
				// only a target flying away is led; one that turns towards the player is met head on
				double away = targetVelocity.lengthSqr() > 1.0e-4 ? Math.max(0.0, targetVelocity.normalize().dot(line)) : 0.0;
				point = point.add(targetVelocity.scale(lead * away / Math.max(targetVelocity.length(), 0.5)));
			}
			delta = point.subtract(eye);
		}
		double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
		float yaw = (float) Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90.0F;
		float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, flat));
		if (forward) {
			// too far ahead: nose up to lose speed without turning away from the course
			pitch = Math.max(-90.0F, pitch - (float) Math.min(25.0, Math.max(0.0, aheadOfTarget - lead) * 5.0));
		}
		boolean pullUp = pullUpTicks > 0;
		if (pullUp) {
			pitch = PULL_UP_PITCH;
		}
		float share = (float) (1.0 - Math.exp(-smoothness * (close || pullUp ? 2.5 : 1.0) * seconds));
		float max = (float) (turnSpeed * 20.0 * seconds);

		// almost straight above or below the yaw is meaningless and would spin the camera
		float yawError = Mth.wrapDegrees(yaw - player.getYRot());
		if (Math.abs(yawError) > 150.0F && turnSide != 0.0F) {
			// almost straight behind: keep turning to the same side instead of twitching left and right
			yawError = Math.abs(yawError) * turnSide;
		} else {
			turnSide = Math.signum(yawError);
		}
		float yawStep = pullUp || flat < 1.0 ? 0.0F : Mth.clamp(yawError * share, -max, max);
		float pitchStep = Mth.clamp((pitch - player.getXRot()) * share, -max, max);

		player.setYRot(player.getYRot() + yawStep);
		player.setXRot(Mth.clamp(player.getXRot() + pitchStep, -90.0F, 90.0F));
		player.yRotO += yawStep;
		player.xRotO += pitchStep;
	}

	/** A square around the target, or an arrow with the distance when it is off screen. */
	private void drawMarker(GuiGraphicsExtractor graphics, DeltaTracker tracker) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Player other = target;
		if (!showMarker || !enabled || player == null || other == null || other.isRemoved()) {
			return;
		}

		float partial = tracker.getGameTimeDeltaPartialTick(false);
		Vec3 center = other.getPosition(partial).add(0.0, other.getBbHeight() / 2.0, 0.0);
		Camera camera = mc.gameRenderer.mainCamera();
		Vec3 offset = center.subtract(camera.position());
		Vector3fc front = camera.forwardVector();
		boolean visible = offset.x * front.x() + offset.y * front.y() + offset.z * front.z() > 0.1;

		double reach = player.entityInteractionRange();
		boolean inReach = other.getBoundingBox().distanceToSqr(player.getEyePosition()) <= reach * reach;
		int color = inReach ? 0xFFFF4040 : 0xFFFFFFFF;
		int width = graphics.guiWidth();
		int height = graphics.guiHeight();
		String info = other.getScoreboardName() + "  " + Math.round(other.getHealth() + other.getAbsorptionAmount())
				+ " HP  " + Math.round(player.distanceTo(other)) + " m";

		if (visible) {
			Vec3 screen = mc.gameRenderer.projectPointToScreen(center);
			int x = (int) Math.round((screen.x + 1.0) / 2.0 * width);
			int y = (int) Math.round((1.0 - screen.y) / 2.0 * height);
			if (x >= 0 && x < width && y >= 0 && y < height) {
				int half = (int) Mth.clamp(160.0 / Math.max(offset.length(), 1.0), 7.0, 24.0);
				corners(graphics, x, y, half, color);
				graphics.centeredText(mc.font, info, x, y - half - 11, color);
				return;
			}
		}

		Vector3fc leftSide = camera.leftVector();
		boolean left = offset.x * leftSide.x() + offset.y * leftSide.y() + offset.z * leftSide.z() > 0.0;
		String arrow = left ? "<<  " + info : info + "  >>";
		graphics.centeredText(mc.font, arrow, left ? width / 4 : width * 3 / 4, height / 2 + 12, color);
	}

	private static void corners(GuiGraphicsExtractor graphics, int x, int y, int half, int color) {
		int length = Math.max(3, half / 2);
		for (int sideX = -1; sideX <= 1; sideX += 2) {
			for (int sideY = -1; sideY <= 1; sideY += 2) {
				int cornerX = x + sideX * half;
				int cornerY = y + sideY * half;
				int endX = cornerX - sideX * length;
				int endY = cornerY - sideY * length;
				graphics.fill(Math.min(cornerX, endX), cornerY - 1, Math.max(cornerX, endX), cornerY + 1, color);
				graphics.fill(cornerX - 1, Math.min(cornerY, endY), cornerX + 1, Math.max(cornerY, endY), color);
			}
		}
	}

	private SettingsScreen menu() {
		return new SettingsScreen(List.of(
				toggle("crits", () -> critsOnly, () -> critsOnly = !critsOnly),
				toggle("forward", () -> forwardMode, () -> {
					forwardMode = !forwardMode;
					chasing = false;
				}),
				toggle("fireworks", () -> autoFirework, () -> autoFirework = !autoFirework),
				toggle("walls", () -> avoidWalls, () -> avoidWalls = !avoidWalls),
				toggle("marker", () -> showMarker, () -> showMarker = !showMarker),
				toggle("status", () -> showStatus, () -> showStatus = !showStatus)
		), List.of(
				value("lead", () -> lead, next -> lead = next, LEAD_STEP, 0.0, MAX_LEAD),
				value("range", () -> range, next -> range = next, 10.0, 10.0, 150.0),
				value("smoothness", () -> smoothness, next -> smoothness = next, 1.0, 1.0, 30.0),
				value("close", () -> closeRange, next -> closeRange = next, 1.0, 0.0, 15.0),
				value("prediction", () -> prediction, next -> prediction = next, 0.5, 0.0, 10.0),
				value("firework_distance", () -> fireworkDistance, next -> fireworkDistance = next, 5.0, 5.0, 60.0)
		));
	}

	private SettingsScreen.Toggle toggle(String name, BooleanSupplier value, Runnable flip) {
		return new SettingsScreen.Toggle(name, value, () -> {
			flip.run();
			save();
		});
	}

	private SettingsScreen.Value value(String name, DoubleSupplier value, DoubleConsumer set,
			double step, double min, double max) {
		return new SettingsScreen.Value(name, value, next -> {
			set.accept(next);
			save();
		}, step, min, max);
	}

	/** Whether a hit made right now is a critical one. */
	private static boolean canCrit(LocalPlayer player) {
		return !player.onGround() && player.fallDistance > 0 && player.getY() < player.yo
				&& !player.onClimbable() && !player.isInWater() && !player.isPassenger()
				&& !player.hasEffect(MobEffects.BLINDNESS);
	}

	/** Hits when the target is within reach and the attack is charged. */
	private void attack(Minecraft mc, LocalPlayer player, Player other) {
		if (player.isUsingItem() || (critsOnly && !canCrit(player))) {
			return;
		}
		// the usual full charge; slightly less is accepted if the target is about to get away
		boolean leaving = other.position().subtract(player.position())
				.dot(targetVelocity.subtract(player.position().subtract(player.xo, player.yo, player.zo))) > 0.0;
		float charge = player.getAttackStrengthScale(leaving ? 0.5F : 0.0F);
		if (leaving ? charge <= 0.9F : charge < 1.0F) {
			return;
		}
		double reach = player.entityInteractionRange();
		if (other.getBoundingBox().distanceToSqr(player.getEyePosition()) > reach * reach
				|| !player.hasLineOfSight(other)) {
			return;
		}
		if (critsOnly && player.isSprinting()) {
			// a sprinting hit is never critical; hit on the next tick, after the server learns of the stop
			player.setSprinting(false);
			return;
		}
		mc.gameMode.attack(player, other);
		player.swing(InteractionHand.MAIN_HAND);
	}

	private void useFirework(Minecraft mc, LocalPlayer player) {
		if (!player.isFallFlying()) {
			return;
		}
		fireworkWait = FIREWORK_PAUSE;
		if (player.getOffhandItem().is(Items.FIREWORK_ROCKET)) {
			mc.gameMode.useItem(player, InteractionHand.OFF_HAND);
			return;
		}
		Inventory inventory = player.getInventory();
		int previous = inventory.getSelectedSlot();
		for (int slot = 0; slot < 9; slot++) {
			if (inventory.getItem(slot).is(Items.FIREWORK_ROCKET)) {
				inventory.setSelectedSlot(slot);
				mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
				inventory.setSelectedSlot(previous);
				// tell the server at once: a tick with the rocket in hand would reset the attack charge
				player.connection.send(new ServerboundSetCarriedItemPacket(previous));
				return;
			}
		}
		message(player, Component.translatable("elytra_target.no_firework"));
	}

	private static Player underCrosshair(Minecraft mc, LocalPlayer player, double degrees, Predicate<Player> filter) {
		Vec3 look = player.getViewVector(1.0F);
		Player best = null;
		double bestDot = Math.cos(Math.toRadians(degrees));
		for (Player other : mc.level.players()) {
			if (other == player || !filter.test(other) || !player.hasLineOfSight(other)) {
				continue;
			}
			double dot = other.getBoundingBox().getCenter().subtract(player.getEyePosition()).normalize().dot(look);
			if (dot > bestDot) {
				best = other;
				bestDot = dot;
			}
		}
		return best;
	}

	private void pickTarget(Minecraft mc, LocalPlayer player) {
		Player picked = underCrosshair(mc, player, 30.0, other -> isValid(player, other, range));
		if (enabled && player.isFallFlying() && picked != null) {
			target = picked;
			message(player, Component.translatable("elytra_target.target", picked.getScoreboardName()));
		}
	}

	/** Adds or removes the player closest to the crosshair from the friend list. */
	private void toggleFriend(Minecraft mc, LocalPlayer player) {
		Player best = underCrosshair(mc, player, 10.0, other -> true);
		if (best == null) {
			return;
		}
		String name = best.getScoreboardName();
		boolean added = friends.add(name);
		if (!added) {
			friends.remove(name);
		}
		target = null;
		save();
		message(player, Component.translatable(added ? "elytra_target.friend_added" : "elytra_target.friend_removed", name));
	}

	private void changeLead(LocalPlayer player, double step) {
		lead = Math.max(0.0, Math.min(MAX_LEAD, lead + step));
		save();
		message(player, Component.translatable("elytra_target.lead", String.valueOf(lead)));
	}

	private void message(LocalPlayer player, Component text) {
		statusWait = 30; // keep the message readable before the target line returns
		player.sendOverlayMessage(text);
	}

	private void load() {
		if (!Files.exists(configFile)) {
			save();
			return;
		}
		Properties properties = new Properties();
		try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
			properties.load(reader);
			lead = Math.max(0.0, Math.min(MAX_LEAD, Double.parseDouble(properties.getProperty("lead", "3.0"))));
			range = Double.parseDouble(properties.getProperty("range", "50.0"));
			turnSpeed = Double.parseDouble(properties.getProperty("turnSpeed", "30.0"));
			smoothness = Math.max(1.0, Double.parseDouble(properties.getProperty("smoothness", "8.0")));
			closeRange = Math.max(0.0, Double.parseDouble(properties.getProperty("closeRange", "6.0")));
			critsOnly = Boolean.parseBoolean(properties.getProperty("critsOnly", "true"));
			prediction = Math.max(0.0, Double.parseDouble(properties.getProperty("prediction", "2.0")));
			fireworkDistance = Double.parseDouble(properties.getProperty("fireworkDistance", "15.0"));
			avoidWalls = Boolean.parseBoolean(properties.getProperty("avoidWalls", "true"));
			autoFirework = Boolean.parseBoolean(properties.getProperty("autoFirework", "false"));
			forwardMode = Boolean.parseBoolean(properties.getProperty("forwardMode", "true"));
			showMarker = Boolean.parseBoolean(properties.getProperty("marker", "true"));
			showStatus = Boolean.parseBoolean(properties.getProperty("showStatus", "true"));
			Arrays.stream(properties.getProperty("friends", "").split(","))
					.map(String::trim).filter(name -> !name.isEmpty()).forEach(friends::add);
			save(); // adds settings that are new in this version to the file
		} catch (IOException | NumberFormatException e) {
			System.err.println("[Elytra Target] Bad config: " + e);
		}
	}

	private void save() {
		Properties properties = new Properties();
		properties.setProperty("lead", String.valueOf(lead));
		properties.setProperty("range", String.valueOf(range));
		properties.setProperty("turnSpeed", String.valueOf(turnSpeed));
		properties.setProperty("smoothness", String.valueOf(smoothness));
		properties.setProperty("closeRange", String.valueOf(closeRange));
		properties.setProperty("critsOnly", String.valueOf(critsOnly));
		properties.setProperty("prediction", String.valueOf(prediction));
		properties.setProperty("fireworkDistance", String.valueOf(fireworkDistance));
		properties.setProperty("avoidWalls", String.valueOf(avoidWalls));
		properties.setProperty("autoFirework", String.valueOf(autoFirework));
		properties.setProperty("showStatus", String.valueOf(showStatus));
		properties.setProperty("forwardMode", String.valueOf(forwardMode));
		properties.setProperty("marker", String.valueOf(showMarker));
		properties.setProperty("friends", String.join(",", friends));
		try (Writer writer = Files.newBufferedWriter(configFile, StandardCharsets.UTF_8)) {
			properties.store(writer, "Elytra Target");
		} catch (IOException e) {
			System.err.println("[Elytra Target] Cannot save config: " + e);
		}
	}
}
