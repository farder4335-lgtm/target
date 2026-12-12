package com.elytratarget;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

/** Elytra combat helper. Works only while the player is gliding. */
public class ElytraTargetClient implements ClientModInitializer {
	public static final String MOD_ID = "elytra_target";

	private static final double LEAD_STEP = 0.5;
	private static final double MAX_LEAD = 15.0;

	private final Path configFile = FabricLoader.getInstance().getConfigDir().resolve("elytra_target.properties");
	private final Set<String> friends = new LinkedHashSet<>();
	private double lead = 3.0;
	private double range = 50.0;
	private double turnSpeed = 30.0;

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
		load();
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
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
		while (fireworkKey.consumeClick()) {
			useFirework(mc, player);
		}

		if (!enabled || !player.isFallFlying() || !player.isAlive()) {
			target = null;
			return;
		}
		if (!isValid(player, target)) {
			target = nearest(mc, player);
			if (target != null) {
				message(player, Component.translatable("elytra_target.target", target.getScoreboardName()));
			}
		}
		if (target != null) {
			aim(player, target);
			attack(mc, player, target);
		}
	}

	private boolean isValid(LocalPlayer player, Player other) {
		return other != null && other != player && other.isAlive() && !other.isRemoved()
				&& !other.isSpectator() && !other.isCreative()
				&& !friends.contains(other.getScoreboardName())
				&& player.distanceTo(other) <= range;
	}

	private Player nearest(Minecraft mc, LocalPlayer player) {
		Player best = null;
		for (Player other : mc.level.players()) {
			if (isValid(player, other) && player.hasLineOfSight(other)
					&& (best == null || player.distanceToSqr(other) < player.distanceToSqr(best))) {
				best = other;
			}
		}
		return best;
	}

	/** Turns towards the target, or ahead of it by the lead distance if it is gliding. */
	private void aim(LocalPlayer player, Player other) {
		Vec3 point = other.getBoundingBox().getCenter();
		if (other.isFallFlying()) {
			Vec3 velocity = new Vec3(other.getX() - other.xo, other.getY() - other.yo, other.getZ() - other.zo);
			if (velocity.lengthSqr() > 0.01) {
				point = point.add(velocity.normalize().scale(lead));
			}
		}

		Vec3 delta = point.subtract(player.getEyePosition());
		double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
		float yaw = (float) Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90.0F;
		float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, flat));
		float max = (float) turnSpeed;

		player.setYRot(player.getYRot() + Mth.clamp(Mth.wrapDegrees(yaw - player.getYRot()), -max, max));
		player.setXRot(Mth.clamp(player.getXRot() + Mth.clamp(pitch - player.getXRot(), -max, max), -90.0F, 90.0F));
	}

	/** Hits once the attack cooldown is full and the target is within reach. */
	private void attack(Minecraft mc, LocalPlayer player, Player other) {
		if (player.isUsingItem() || player.getAttackStrengthScale(0.0F) < 1.0F) {
			return;
		}
		double reach = player.entityInteractionRange();
		if (other.getBoundingBox().distanceToSqr(player.getEyePosition()) > reach * reach
				|| !player.hasLineOfSight(other)) {
			return;
		}
		mc.gameMode.attack(player, other);
		player.swing(InteractionHand.MAIN_HAND);
	}

	private void useFirework(Minecraft mc, LocalPlayer player) {
		if (!player.isFallFlying()) {
			return;
		}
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
				return;
			}
		}
		message(player, Component.translatable("elytra_target.no_firework"));
	}

	/** Adds or removes the player closest to the crosshair from the friend list. */
	private void toggleFriend(Minecraft mc, LocalPlayer player) {
		Vec3 look = player.getViewVector(1.0F);
		Player best = null;
		double bestDot = Math.cos(Math.toRadians(10.0));
		for (Player other : mc.level.players()) {
			if (other == player || !player.hasLineOfSight(other)) {
				continue;
			}
			double dot = other.getBoundingBox().getCenter().subtract(player.getEyePosition()).normalize().dot(look);
			if (dot > bestDot) {
				best = other;
				bestDot = dot;
			}
		}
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

	private static void message(LocalPlayer player, Component text) {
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
			Arrays.stream(properties.getProperty("friends", "").split(","))
					.map(String::trim).filter(name -> !name.isEmpty()).forEach(friends::add);
		} catch (IOException | NumberFormatException e) {
			System.err.println("[Elytra Target] Bad config: " + e);
		}
	}

	private void save() {
		Properties properties = new Properties();
		properties.setProperty("lead", String.valueOf(lead));
		properties.setProperty("range", String.valueOf(range));
		properties.setProperty("turnSpeed", String.valueOf(turnSpeed));
		properties.setProperty("friends", String.join(",", friends));
		try (Writer writer = Files.newBufferedWriter(configFile, StandardCharsets.UTF_8)) {
			properties.store(writer, "Elytra Target");
		} catch (IOException e) {
			System.err.println("[Elytra Target] Cannot save config: " + e);
		}
	}
}
