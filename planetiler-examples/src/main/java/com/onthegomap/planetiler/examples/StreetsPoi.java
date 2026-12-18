package com.onthegomap.planetiler.examples;

import com.onthegomap.planetiler.reader.SourceFeature;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class StreetsPoi {
  private record Rule(String key, Set<String> values) {
    Rule(String key, String... values) {
      this(key, Set.of(values));
    }
  }

  record Match(String key, String value, String category) {
    boolean showInOverview() {
      return switch (category) {
        case "station", "bus_station", "hospital", "university", "museum", "monument", "mall", "stadium" -> true;
        default -> false;
      };
    }
  }

  // The first matching OSM tag wins when one object has multiple classifications.
  private static final List<Rule> RULES = List.of(
    new Rule("railway", "station", "halt", "tram_stop", "subway_entrance"),
    new Rule("highway", "bus_stop"),
    new Rule("historic", "monument", "memorial"),
    new Rule("amenity", "restaurant", "cafe", "fast_food", "food_court", "bar", "pub", "ice_cream", "library",
      "toilets", "drinking_water", "pharmacy", "dentist", "doctors", "clinic", "hospital", "bank", "atm",
      "fountain", "police", "fire_station", "post_office", "marketplace", "fuel", "charging_station", "parking",
      "bicycle_parking", "bus_station", "school", "university", "college", "kindergarten", "place_of_worship",
      "community_centre", "cinema", "theatre", "arts_centre", "boat_rental"),
    new Rule("healthcare", "hospital", "clinic", "doctor", "dentist", "pharmacy"),
    new Rule("tourism", "hotel", "hostel", "guest_house", "museum", "gallery", "attraction", "artwork",
      "information", "viewpoint"),
    new Rule("leisure", "garden", "playground", "fitness_station", "fitness_centre", "sports_centre",
      "swimming_pool", "pitch", "track", "dog_park", "stadium", "sports_hall"),
    new Rule("shop", "convenience", "mall", "supermarket", "department_store", "bakery", "clothes", "beauty",
      "hairdresser", "florist", "chemist"),
    new Rule("office", "diplomatic"),
    new Rule("man_made", "pier")
  );

  private static final Map<String, String> CATEGORY_ALIASES = Map.of(
    "halt", "station",
    "tram_stop", "station",
    "memorial", "monument",
    "doctors", "doctor"
  );

  private StreetsPoi() {}

  static Match match(SourceFeature feature) {
    for (var rule : RULES) {
      var value = feature.getString(rule.key(), "");
      if (rule.values().contains(value)) {
        return new Match(rule.key(), value, CATEGORY_ALIASES.getOrDefault(value, value));
      }
    }

    var transport = feature.getString("public_transport", "");
    if ("station".equals(transport)) {
      return new Match("public_transport", transport, feature.hasTag("bus", "yes") ? "bus_station" : "station");
    }
    if ("platform".equals(transport) && feature.hasTag("bus", "yes")) {
      return new Match("public_transport", transport, "bus_stop");
    }
    return null;
  }
}
