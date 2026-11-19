package app.freerouting.rules;

import java.io.Serializable;
import java.util.Locale;

/**
 * How a copper pour (a KiCad zone) is filled, in the terms of KiCad's zone filler: the clearance it
 * keeps from copper of other nets, the narrowest copper it keeps, how it connects the pads of its
 * own net, and its priority over overlapping pours of other nets.
 *
 * <p>Lengths are in micrometers. A Specctra design carries only the outline of a pour; these
 * settings come from the KiCad board ({@code .kicad_board.json}).
 *
 * @param clearanceUm the zone clearance (Zone properties > Clearance); the clearance to an item of
 *     another net is the larger of this and the clearance of the design between the two
 * @param minThicknessUm the minimum width of the fill: narrower copper is removed
 * @param padConnection how pads of the pour's net connect to it
 * @param thermalGapUm the gap between a pad and the fill around a thermal relief
 * @param spokeWidthUm the width of a thermal relief spoke
 * @param priority the zone priority: a pour of higher priority is filled first and keeps the
 *     clearance from the pours of other nets below it
 */
public record PourSettings(
    double clearanceUm,
    double minThicknessUm,
    Connection padConnection,
    double thermalGapUm,
    double spokeWidthUm,
    int priority)
    implements Serializable {

  /** How a pad connects to a pour of its net (KiCad's zone connection). */
  public enum Connection {
    /** The fill covers the pad. */
    SOLID,
    /** A gap around the pad, bridged by spokes. */
    THERMAL,
    /** Thermal reliefs for plated through-hole pads, solid for the others. */
    THERMAL_THT,
    /** The pad keeps the clearance from the fill: no connection. */
    NONE;

    /** Parses the names used by the {@code .kicad_board.json} file; null for "inherit". */
    public static Connection parse(String name) {
      if (name == null) {
        return null;
      }
      return switch (name.toLowerCase(Locale.ROOT)) {
        case "solid", "full" -> SOLID;
        case "thermal" -> THERMAL;
        case "thermal_tht" -> THERMAL_THT;
        case "none" -> NONE;
        default -> null;
      };
    }

    /** The connection of a pad, resolving {@link #THERMAL_THT} by whether the pad is drilled. */
    public Connection forPad(boolean throughHole) {
      if (this == THERMAL_THT) {
        return throughHole ? THERMAL : SOLID;
      }
      return this;
    }
  }

  /** What a pour without KiCad settings behaves like: solid, no extra clearance, no minimum. */
  public static PourSettings defaults() {
    return new PourSettings(0.0, 0.0, Connection.SOLID, 0.0, 0.0, 0);
  }
}
