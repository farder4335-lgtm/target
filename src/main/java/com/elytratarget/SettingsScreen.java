package com.elytratarget;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;

/** In-game settings menu: switches on the left, numbers on the right. */
final class SettingsScreen extends Screen {
	record Toggle(String name, BooleanSupplier value, Runnable flip) {
	}

	record Value(String name, DoubleSupplier value, DoubleConsumer set, double step, double min, double max) {
	}

	private static final int ROW = 22;

	private final List<Toggle> toggles;
	private final List<Value> values;

	SettingsScreen(List<Toggle> toggles, List<Value> values) {
		super(Component.translatable("elytra_target.menu"));
		this.toggles = toggles;
		this.values = values;
	}

	@Override
	protected void init() {
		int left = width / 2 - 155;
		int right = width / 2 + 5;
		int top = Math.max(30, height / 2 - Math.max(toggles.size(), values.size()) * ROW / 2);
		addRenderableWidget(new StringWidget(width / 2 - 155, top - 18, 310, 12, title, font));

		int y = top;
		for (Toggle toggle : toggles) {
			addRenderableWidget(Button.builder(label(toggle), button -> {
				toggle.flip().run();
				button.setMessage(label(toggle));
			}).bounds(left, y, 150, 20).build());
			y += ROW;
		}

		y = top;
		for (Value value : values) {
			Button text = Button.builder(label(value), button -> {
			}).bounds(right + 22, y, 106, 20).build();
			text.active = false;
			addRenderableWidget(text);
			addRenderableWidget(Button.builder(Component.literal("-"), button -> change(value, -1, text))
					.bounds(right, y, 20, 20).build());
			addRenderableWidget(Button.builder(Component.literal("+"), button -> change(value, 1, text))
					.bounds(right + 130, y, 20, 20).build());
			y += ROW;
		}
	}

	private static void change(Value value, int direction, Button text) {
		double next = value.value().getAsDouble() + direction * value.step();
		value.set().accept(Math.max(value.min(), Math.min(value.max(), next)));
		text.setMessage(label(value));
	}

	private static Component label(Toggle toggle) {
		return Component.translatable("elytra_target.menu." + toggle.name(),
				Component.translatable(toggle.value().getAsBoolean() ? "elytra_target.yes" : "elytra_target.no"));
	}

	private static Component label(Value value) {
		return Component.translatable("elytra_target.menu." + value.name(),
				String.valueOf(value.value().getAsDouble()));
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
