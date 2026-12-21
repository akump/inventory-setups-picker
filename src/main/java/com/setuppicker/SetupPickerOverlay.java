package com.setuppicker;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

/**
 * Draws the picker: as a popup while it has been opened with the hotkey, otherwise beside the bank
 * whenever the bank is open.
 */
@Singleton
public class SetupPickerOverlay extends Overlay
{
	private static final int PALETTE_WIDTH = 240;

	private final Client client;
	private final SetupPickerConfig config;
	private final PickerModel model;
	private final SetupIcons icons;
	private final BossIcons bossIcons;
	private final PickerStyle style;

	// Layout of the last rendered frame, read by the input listeners. Null while the picker isn't showing.
	private volatile PickerLayout layout;
	private volatile String status = "";
	private volatile Point mouse;
	// Where the bank and the canvas were in the last rendered frame that had the list beside the bank
	private volatile Rectangle bankBounds;
	private volatile Rectangle canvas;
	// While the list beside the bank is being dragged: where its corner is from the bank's. Else null.
	private volatile Point dragOffset;
	// Where the popup's corner is when it hasn't been moved, in the last rendered frame that had the popup
	private volatile Point popupHome;
	// While the popup is being dragged: how far its corner is from there. Else null.
	private volatile Point popupDrag;
	// When the bank last opened, until it has finished building, so the list isn't drawn where the bank is
	// before the game has laid it out. 0 once it has.
	private volatile long bankOpening;
	// Where the bank was in the frame before, to wait for it to stop moving
	private Rectangle bankBefore;

	// Long enough for the bank to build, in case the game skips the script that says it has
	private static final long BANK_OPENING_MAX_MS = 1000;

	@Inject
	SetupPickerOverlay(Client client, SetupPickerConfig config, PickerModel model, ItemManager itemManager,
		BossIcons bossIcons, PickerStyle style)
	{
		this.client = client;
		this.config = config;
		this.model = model;
		this.icons = new SetupIcons(itemManager);
		this.bossIcons = bossIcons;
		this.style = style;
		// Positions itself, in canvas coordinates
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	public PickerLayout getLayout()
	{
		return layout;
	}

	/**
	 * Message to show in place of the list when there are no setups.
	 */
	public void setStatus(String status)
	{
		this.status = status;
	}

	/**
	 * The bank has opened, and the list waits until it has been built before showing beside it.
	 */
	public void bankOpened()
	{
		bankOpening = System.currentTimeMillis();
	}

	/**
	 * The bank has been built, so it's where it is going to stay.
	 */
	public void bankBuilt()
	{
		bankOpening = 0;
	}

	public void clearLayout()
	{
		layout = null;
		mouse = null;
		dragOffset = null;
		popupDrag = null;
	}

	/**
	 * Show the list beside the bank, or the popup if that's what is showing, with its top left corner here on the
	 * canvas, while it is being dragged.
	 */
	public void dragTo(Point corner)
	{
		final PickerLayout shown = layout;
		final Point home = popupHome;
		if (shown != null && shown.isPalette())
		{
			if (home != null)
			{
				popupDrag = new Point(corner.x - home.x, corner.y - home.y);
			}
			return;
		}
		final Rectangle bank = bankBounds;
		if (bank != null)
		{
			// kept as the place without a frame, which is what is saved
			dragOffset = PickerLayout.offsetFor(bank, corner, config.width(), style.getFrame());
		}
	}

	/**
	 * Where the list has been dragged to, from the bank's top left corner and kept on the canvas, for saving.
	 * Null if it hasn't been.
	 */
	public Point getDragOffset()
	{
		final Point offset = dragOffset;
		final Rectangle bank = bankBounds;
		final Rectangle area = canvas;
		if (offset == null || bank == null || area == null)
		{
			return null;
		}
		return PickerLayout.keepOnCanvas(bank, area, offset, config.width(), style.getFrame());
	}

	/**
	 * How far the popup has been dragged from where it starts out, as far as it could go on the canvas, for saving.
	 * Null if it hasn't been.
	 */
	public Point getPopupDragOffset()
	{
		final PickerLayout shown = layout;
		final Point home = popupHome;
		if (popupDrag == null || shown == null || !shown.isPalette() || home == null)
		{
			return null;
		}
		return new Point(shown.getBounds().x - home.x, shown.getBounds().y - home.y);
	}

	/**
	 * Go back to showing the list, and the popup, where they are saved as being.
	 */
	public void endDrag()
	{
		dragOffset = null;
		popupDrag = null;
	}

	/**
	 * @param mouse where the mouse is over the picker, which is kept from the game (see PickerInput), or null
	 *              when it's elsewhere
	 */
	public void setMouse(Point mouse)
	{
		this.mouse = mouse;
	}

	@Override
	public Dimension render(Graphics2D graphics)
	{
		style.refresh();
		final PickerLayout.Frame frame = style.getFrame();
		final PickerModel.View view = model.view();
		final int rowHeight = config.showIcons() ? PickerLayout.ROW_HEIGHT_ICONS : PickerLayout.ROW_HEIGHT_TEXT;
		final PickerLayout newLayout;
		// the open setup's strip, there whether or not one is open, so the rows don't move when one opens or closes
		final boolean openSetup = config.showOpenSetup();
		// which side of the picker its box of notes goes on, given the choice
		boolean notesOnLeft = false;
		if (view.isPaletteOpen())
		{
			final Rectangle area = new Rectangle(client.getCanvasWidth(), client.getCanvasHeight());
			popupHome = PickerLayout.computePalette(area, PALETTE_WIDTH, view.getRows().size(), rowHeight,
				config.popupRows(), frame, null, openSetup).getBounds().getLocation();
			final Point dragged = popupDrag;
			newLayout = PickerLayout.computePalette(area, PALETTE_WIDTH, view.getRows().size(), rowHeight,
				config.popupRows(), frame, dragged != null ? dragged : config.popupOffset(), openSetup);
		}
		else
		{
			final Widget bank = config.showBesideBank() ? client.getWidget(InterfaceID.Bankmain.UNIVERSE) : null;
			if (bank == null || bank.isHidden())
			{
				bankBefore = null;
				layout = null;
				return null;
			}
			// Until the bank is built, and has stopped moving, it isn't yet where it is going to be, and drawing the
			// list beside it then would show it in one place and then jump it to another
			final Rectangle bankNow = bank.getBounds();
			final boolean moved = !bankNow.equals(bankBefore);
			bankBefore = bankNow;
			final long opening = bankOpening;
			if (moved || (opening != 0 && System.currentTimeMillis() - opening < BANK_OPENING_MAX_MS))
			{
				layout = null;
				return null;
			}
			final Rectangle area = new Rectangle(client.getCanvasWidth(), client.getCanvasHeight());
			final Point dragged = dragOffset;
			final Point offset = dragged != null ? dragged : config.bankOffset();
			if (offset != null)
			{
				newLayout = PickerLayout.computeMoved(bank.getBounds(), area, offset, config.width(), config.collapsed(),
					view.getRows().size(), rowHeight, config.bankRows(), frame, openSetup);
			}
			else
			{
				newLayout = PickerLayout.compute(bank.getBounds(), area.width,
					config.side() == SetupPickerConfig.Side.LEFT, config.width(), config.collapsed(), config.verticalWhenCollapsed(),
					view.getRows().size(), rowHeight, config.bankRows(), frame, openSetup);
			}
			bankBounds = bank.getBounds();
			canvas = area;
			// away from the bank, rather than over it
			notesOnLeft = newLayout.getBounds().x < bank.getBounds().x;
		}
		// clamps the scroll position to what now fits, so take the view afterwards
		model.setVisibleRows(newLayout.getVisibleRows());
		layout = newLayout;

		// over the picker the game doesn't know where the mouse is; anywhere else it does
		final Point hidden = mouse;
		final net.runelite.api.Point seen = client.getMouseCanvasPosition();
		// unless the picker has since moved out from under it
		final Point hover = hidden != null && newLayout.getBounds().contains(hidden) ? hidden : (seen == null ? null : new Point(seen.getX(), seen.getY()));
		final String title = config.source() == SetupPickerConfig.Source.BANK_TAGS ? "Bank tags" : "Setups";
		final PickerPainter painter = new PickerPainter(style.getTheme(), title, style.getSkin(), config.draggable());
		final PickerModel.View clamped = model.view();
		painter.paint(graphics, newLayout, clamped,
			hover,
			config.showIcons() ? this::icon : null,
			FontManager.getRunescapeSmallFont(), status);
		painter.paintNotes(graphics, newLayout, clamped, hover, FontManager.getRunescapeSmallFont(),
			new Rectangle(client.getCanvasWidth(), client.getCanvasHeight()), notesOnLeft);
		return null;
	}

	/**
	 * The boss's icon for a setup named after a boss, when that's on, else the setup's own icon.
	 */
	private BufferedImage icon(SetupEntry setup)
	{
		if (config.bossIcons())
		{
			final BufferedImage boss = bossIcons.get(setup.getName(), PickerPainter.ICON_WIDTH, PickerPainter.ICON_HEIGHT);
			if (boss != null)
			{
				return boss;
			}
		}
		return icons.get(setup.getIconItemId());
	}
}
