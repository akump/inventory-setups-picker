package com.setuppicker;

import com.google.inject.Binder;
import com.google.inject.Provides;
import java.awt.Point;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.inject.Inject;
import net.runelite.api.ChatMessageType;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.WidgetClosed;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatColorType;
import net.runelite.client.chat.ChatMessageBuilder;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.config.Keybind;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.PluginChanged;
import net.runelite.client.events.PluginMessage;
import net.runelite.client.events.ProfileChanged;
import net.runelite.client.input.KeyManager;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDependency;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.plugins.banktags.BankTagsPlugin;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.Text;

@PluginDescriptor(
	name = "Inventory Setups Picker",
	description = "Hotkey search for your Inventory Setups and Bank Tag Layouts: open any setup or bank tag by typing its name",
	tags = {"inventory", "setups", "loadout", "preset", "gear", "bank", "tags", "tag", "layout", "layouts", "hotkey", "search", "quick", "switch", "picker"}
)
// for its BankTagsService
@PluginDependency(BankTagsPlugin.class)
public class SetupPickerPlugin extends Plugin
{
	private static final String INVENTORY_SETUPS_PLUGIN_NAME = "Inventory Setups";
	private static final String BANK_TAGS_PLUGIN_NAME = "Bank Tags";
	// The latest version with something new to tell of, and what is said about it, once, at the next login.
	// A release with nothing to announce leaves both as they are.
	static final String NEWS_VERSION = "1.7.1";
	static final String NEWS = "Inventory Setups Picker " + NEWS_VERSION + ": the open setup is named under the search box."
		+ " Click it to show the setup in the bank again, or its cross to close it. Show open setup hides it.";

	@Inject
	private ClientThread clientThread;

	@Inject
	private ConfigManager configManager;

	@Inject
	private PluginManager pluginManager;

	@Inject
	private ChatMessageManager chatMessageManager;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private MouseManager mouseManager;

	@Inject
	private KeyManager keyManager;

	@Inject
	private ChatboxKeyGuard chatboxKeyGuard;

	@Inject
	private SetupPickerConfig config;

	@Inject
	private SetupRepository repository;

	@Inject
	private PickerModel model;

	@Inject
	private SetupPickerOverlay overlay;

	@Inject
	private PickerInput input;

	@Inject
	private SpellbookOverlay spellbookOverlay;

	@Inject
	private DifferencesOverlay differencesOverlay;

	@Inject
	private SetupTips tips;

	@Inject
	private PickerStyle style;

	@Inject
	private PlatformModifier platformModifier;

	// A first install has no news to catch up on: it is welcomed instead, at the next login
	private boolean welcomePending;

	private final AtomicBoolean refreshQueued = new AtomicBoolean();
	private final RecentTagTracker recentTagTracker = new RecentTagTracker();
	// The names of the bank tags listed, by their standardized form. Client thread only.
	private Map<String, String> bankTagNames = Collections.emptyMap();

	@Override
	public void configure(Binder binder)
	{
		binder.bind(PickerModel.class).asEagerSingleton();
	}

	@Provides
	SetupPickerConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(SetupPickerConfig.class);
	}

	@Override
	protected void startUp()
	{
		// Nothing saved at all means a first install, rather than an update from before the news was kept track of
		if (config.lastSeenVersion().isEmpty()
			&& configManager.getConfigurationKeys(SetupPickerConfig.GROUP + ".").isEmpty())
		{
			configManager.setConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_SEEN_VERSION, NEWS_VERSION);
			welcomePending = true;
		}
		overlayManager.add(overlay);
		overlayManager.add(spellbookOverlay);
		overlayManager.add(differencesOverlay);
		mouseManager.registerMouseListener(input);
		mouseManager.registerMouseWheelListener(input);
		keyManager.registerKeyListener(input);

		queueRefresh();
		// Inventory Setups only announces the active setup when it changes, so ask once for the current one
		clientThread.invokeLater(() ->
		{
			final String name = repository.queryActiveSetup();
			model.setActiveSetup(name);
			differencesOverlay.setHighlight(repository.loadHighlight(name));
			recentTagTracker.reset();
		});
	}

	@Override
	protected void shutDown()
	{
		overlayManager.remove(overlay);
		overlayManager.remove(spellbookOverlay);
		overlayManager.remove(differencesOverlay);
		mouseManager.unregisterMouseListener(input);
		mouseManager.unregisterMouseWheelListener(input);
		keyManager.unregisterKeyListener(input);
		clientThread.invoke(chatboxKeyGuard::restore);
		overlay.clearLayout();
		model.resetSearch();
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message)
	{
		if (!SetupRepository.NAMESPACE.equals(message.getNamespace()))
		{
			return;
		}
		if (SetupRepository.MSG_SETUPS_CHANGED.equals(message.getName()))
		{
			queueRefresh();
		}
		else if (SetupRepository.MSG_ACTIVE_SETUP_CHANGED.equals(message.getName()))
		{
			final Object active = message.getData().get(SetupRepository.DATA_ACTIVE_SETUP);
			final String name = active instanceof String ? (String) active : "";
			// This message also comes for every edit to the open setup, which isn't opening it
			final boolean opened = !name.isEmpty() && !name.equals(model.view().getActiveSetup());
			model.setActiveSetup(name);
			if (opened)
			{
				tips.onSetupOpened(name, repository.loadSetupJson(name));
			}
			differencesOverlay.setHighlight(repository.loadHighlight(name));
			if (!name.isEmpty() && config.source().hasSetups())
			{
				// This message also comes for every edit to the open setup, which leaves the list as it is
				markUsed(name);
			}
		}
	}

	/**
	 * @param key the key of the setup or bank tag that has just been opened
	 */
	private void markUsed(String key)
	{
		if (config.recentCount() <= 0)
		{
			return;
		}
		// Saving it is a config change of this plugin's, which reloads the list in its new order
		final List<String> recent = repository.loadRecent();
		final List<String> updated = SetupRepository.markUsed(recent, key);
		if (updated != recent)
		{
			repository.saveRecent(updated);
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		// a color, the resource pack setting, or something that reskins the game's interfaces
		style.onConfigChanged(event.getGroup(), event.getKey());

		// Favoriting, recoloring or changing a setup's icon rewrites its saved json without a setups-changed message
		// and neither does anything done to a section
		final boolean setupEdited = SetupRepository.CONFIG_GROUP.equals(event.getGroup())
			&& (event.getKey().startsWith(SetupRepository.CONFIG_KEY_SETUP_PREFIX)
			|| SetupRepository.CONFIG_KEY_SECTIONS.equals(event.getKey()));
		// creating, deleting, renaming or reordering tag tabs, or changing a tab's icon
		final boolean bankTagEdited = SetupRepository.BANK_TAGS_CONFIG_GROUP.equals(event.getGroup())
			&& (SetupRepository.BANK_TAGS_TABS_KEY.equals(event.getKey())
			|| event.getKey().startsWith(SetupRepository.BANK_TAGS_ICON_PREFIX));
		if (SetupPickerConfig.GROUP.equals(event.getGroup()) && SetupPickerConfig.KEY_SIDE.equals(event.getKey()))
		{
			// choosing a side puts a list that has been dragged elsewhere back beside the bank
			setBankOffset(null);
		}
		if (setupEdited || bankTagEdited || SetupPickerConfig.GROUP.equals(event.getGroup()))
		{
			queueRefresh();
		}
	}

	@Subscribe
	public void onProfileChanged(ProfileChanged event)
	{
		style.invalidate();
		clientThread.invokeLater(recentTagTracker::reset);
		queueRefresh();
	}

	@Subscribe
	public void onPluginChanged(PluginChanged event)
	{
		final String name = event.getPlugin().getName();
		if (INVENTORY_SETUPS_PLUGIN_NAME.equals(name) || BANK_TAGS_PLUGIN_NAME.equals(name))
		{
			queueRefresh();
		}
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded event)
	{
		if (event.getGroupId() == InterfaceID.BANKMAIN)
		{
			overlay.bankOpened();
			queueRefresh();
		}
	}

	@Subscribe
	public void onScriptPostFired(ScriptPostFired event)
	{
		if (event.getScriptId() == ScriptID.BANKMAIN_FINISHBUILDING)
		{
			overlay.bankBuilt();
		}
	}

	@Subscribe
	public void onWidgetClosed(WidgetClosed event)
	{
		// the popup is independent of the bank, so only a search in the list beside it ends here
		if (event.getGroupId() == InterfaceID.BANKMAIN && !model.view().isPaletteOpen())
		{
			model.resetSearch();
		}
	}

	@Subscribe
	public void onClientTick(ClientTick event)
	{
		chatboxKeyGuard.sync(model.view().isSearchFocused());
		input.tick();

		// Bank Tags has no message for its open tag changing, so keep an eye on it
		// Under the name it's listed by, as Bank Tags doesn't mind how a tag's name is capitalized. One that isn't
		// listed counts as none: Inventory Setups opens a tag of its own to filter the bank.
		final String bankTag = bankTagNames.getOrDefault(Text.standardize(repository.queryActiveBankTag()), "");
		model.setActiveBankTag(bankTag);
		if (recentTagTracker.observe(bankTag))
		{
			markUsed(SetupEntry.bankTagKey(bankTag));
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		// Nothing is drawn outside the game, so don't leave the keyboard captured by an invisible popup
		if (event.getGameState() != GameState.LOGGED_IN)
		{
			recentTagTracker.reset();
			model.resetSearch();
		}
		else if (welcomePending)
		{
			// This state comes again after every loading screen, so it's cleared before anything else
			welcomePending = false;
			if (config.showTips())
			{
				say(welcome(config.openKey(), config.requireModifier(), platformModifier.get()));
			}
		}
		else if (!NEWS_VERSION.equals(config.lastSeenVersion()))
		{
			// This state comes again after every loading screen, so it's marked as seen before anything else
			configManager.setConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_SEEN_VERSION, NEWS_VERSION);
			say(NEWS);
		}
	}

	private void say(String message)
	{
		chatMessageManager.queue(QueuedMessage.builder()
			.type(ChatMessageType.CONSOLE)
			.runeLiteFormattedMessage(new ChatMessageBuilder().append(ChatColorType.HIGHLIGHT).append(message).build())
			.build());
	}

	/**
	 * What a first install is told: how to open the popup, with the hotkey as it is set.
	 *
	 * @param modifier the platform's modifier, Cmd or Ctrl, as an extended modifier mask
	 */
	static String welcome(Keybind hotkey, boolean requireModifier, int modifier)
	{
		final String keys;
		if (hotkey.getKeyCode() == KeyEvent.VK_UNDEFINED)
		{
			keys = "the hotkey in its settings";
		}
		else
		{
			// spelt out: the client's own names, such as a Mac's ⌘, aren't in the chat's font
			keys = (!requireModifier ? "" : modifier == InputEvent.META_DOWN_MASK ? "Cmd+" : "Ctrl+")
				+ KeyEvent.getKeyText(hotkey.getKeyCode());
		}
		return "Inventory Setups Picker: press " + keys + " to open any setup by typing its name, or use the list"
			+ " beside the bank.";
	}

	/**
	 * Open the setup, or close it if it's the one already open. A bank tag is opened either way, which for the
	 * one already open changes nothing, the same as clicking its tab.
	 */
	void toggleSetup(SetupEntry setup)
	{
		if (!setup.isBankTag() && model.view().isActive(setup))
		{
			clientThread.invoke(() -> repository.close(setup.getName()));
		}
		else
		{
			openSetup(setup);
		}
	}

	/**
	 * Close the setup that's open, if there is one.
	 */
	void closeActiveSetup()
	{
		final String name = model.view().getActiveSetup();
		if (!name.isEmpty())
		{
			clientThread.invoke(() -> repository.close(name));
		}
	}

	/**
	 * Open the setup that's open again, which puts the bank back to its view, as picking it again in the side
	 * panel does: Inventory Setups searches the bank for it whether or not it's already the open one.
	 */
	void reopenActiveSetup()
	{
		final String name = model.view().getActiveSetup();
		if (!name.isEmpty())
		{
			clientThread.invoke(() -> repository.open(name));
		}
	}

	void openSetup(SetupEntry setup)
	{
		if (setup.isBankTag())
		{
			// the next client tick sees it open, and counts it as recently used
			clientThread.invoke(() -> repository.openBankTag(setup.getName()));
		}
		else
		{
			clientThread.invoke(() -> repository.open(setup.getName()));
		}
	}

	/**
	 * Collapse a section of the list to its heading, or expand it again, and remember that.
	 */
	void setSectionCollapsed(PickerRow header, boolean collapsed)
	{
		if (model.setSectionCollapsed(header, collapsed))
		{
			// a config change of this plugin's, which reloads the list, the same as it is now
			repository.saveCollapsedSections(model.getCollapsedSections());
		}
	}

	void setCollapsed(boolean collapsed)
	{
		configManager.setConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_COLLAPSED, collapsed);
	}

	/**
	 * @param offset where the list beside the bank has been dragged to, from the bank's top left corner, or null
	 *               to put it back at the bank's side
	 */
	/**
	 * @param offset how far the popup has been dragged from where it starts out, or null to put it back there
	 */
	void setPopupOffset(Point offset)
	{
		if (offset == null)
		{
			configManager.unsetConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_POPUP_OFFSET);
		}
		else
		{
			configManager.setConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_POPUP_OFFSET, offset);
		}
	}

	void setBankOffset(Point offset)
	{
		if (offset == null)
		{
			configManager.unsetConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_BANK_OFFSET);
		}
		else
		{
			configManager.setConfiguration(SetupPickerConfig.GROUP, SetupPickerConfig.KEY_BANK_OFFSET, offset);
		}
	}

	// Several triggers tend to fire together (e.g. every setup's config key on a profile switch), so
	// collapse them into one reload on the client thread.
	private void queueRefresh()
	{
		if (refreshQueued.compareAndSet(false, true))
		{
			clientThread.invokeLater(() ->
			{
				refreshQueued.set(false);
				final List<String> used = repository.loadRecent();
				final List<String> recent = used.subList(0, Math.max(0, Math.min(config.recentCount(), used.size())));
				final SetupPickerConfig.Source source = config.source();
				final boolean setupsOn = isPluginEnabled(INVENTORY_SETUPS_PLUGIN_NAME);
				final boolean bankTagsOn = isPluginEnabled(BANK_TAGS_PLUGIN_NAME);
				final List<SetupEntry> loaded = new ArrayList<>();
				// whatever is listed, the open setup's spellbook can be shown on the bank
				final Map<String, Integer> spellbooks = new HashMap<>();
				for (SetupEntry setup : repository.loadSetups(config.alphabetical(), config.favoritesFirst()))
				{
					if (source.hasSetups())
					{
						loaded.add(setup);
					}
					if (setup.getSpellbook() != SetupEntry.NO_SPELLBOOK)
					{
						spellbooks.put(setup.getName(), setup.getSpellbook());
					}
				}
				spellbookOverlay.setSpellbooks(spellbooks);
				// editing the open setup rewrites its saved json, which brings a refresh
				differencesOverlay.setHighlight(repository.loadHighlight(model.view().getActiveSetup()));
				final Map<String, String> tagNames = new HashMap<>();
				final List<SetupEntry> bankTags = new ArrayList<>();
				// its tabs stay saved while Bank Tags is off, but can't be opened
				if (source.hasBankTags() && bankTagsOn)
				{
					for (SetupEntry tag : repository.loadBankTags())
					{
						bankTags.add(tag);
						tagNames.put(Text.standardize(tag.getName()), tag.getName());
					}
					SetupRepository.sort(bankTags, config.alphabetical(), config.favoritesFirst());
				}
				bankTagNames = tagNames;
				final List<SetupEntry> setups = SetupRepository.arrange(loaded, bankTags, config.alphabetical(),
					config.favoritesFirst(), config.bankTagsPlace());
				final List<SetupSection> sections = config.groupBySection() && source.hasSetups()
					? repository.loadSections() : Collections.emptyList();
				model.setSectionPages(config.sectionPages());
				model.setCollapsedSections(repository.loadCollapsedSections());
				model.setFuzzySearch(config.fuzzySearch());
				model.setShowNotes(config.showNotes());
				model.setStartOnActiveSetup(config.startOnOpenSetup());
				model.setRows(SetupRepository.group(setups, sections, config.alphabetical(), config.favoritesFirst(), recent,
					config.groupBySection(), config.bankTagsPlace()), setups.size());
				overlay.setStatus(status(source, setupsOn, bankTagsOn));
			});
		}
	}

	/**
	 * What to say in place of an empty list.
	 */
	static String status(SetupPickerConfig.Source source, boolean setupsOn, boolean bankTagsOn)
	{
		switch (source)
		{
			case BANK_TAGS:
				return bankTagsOn ? "No bank tags yet" : "Bank Tags is off";
			case BOTH:
				return setupsOn || bankTagsOn ? "Nothing to list yet" : "Both plugins are off";
			default:
				return setupsOn ? "No setups yet" : "Inventory Setups is off";
		}
	}

	private boolean isPluginEnabled(String name)
	{
		for (Plugin plugin : pluginManager.getPlugins())
		{
			if (name.equals(plugin.getName()))
			{
				return pluginManager.isPluginEnabled(plugin);
			}
		}
		return false;
	}
}
