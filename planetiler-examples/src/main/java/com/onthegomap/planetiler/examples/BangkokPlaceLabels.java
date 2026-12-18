package com.onthegomap.planetiler.examples;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.Planetiler;
import com.onthegomap.planetiler.Profile;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.geo.GeoUtils;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.reader.SimpleFeature;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.WithTags;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import com.onthegomap.planetiler.reader.osm.OsmSourceFeature;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.TopologyException;

/** Builds point labels for Bangkok and the districts and subdistricts referenced by its OSM boundaries. */
public final class BangkokPlaceLabels implements Profile {
  private static final long BANGKOK = 92277;
  private static final String LAYER = "place_labels";
  private static final Envelope SEARCH_AREA = new Envelope(GeoUtils.getWorldX(100.20), GeoUtils.getWorldX(101.05),
    GeoUtils.getWorldY(14.10), GeoUtils.getWorldY(13.35));

  private record Names(String local, String english, String chinese) {
    Names(WithTags tags) {
      this(tags.getString("name"), tags.getString("name:en"), tags.getString("name:zh"));
    }

    Names withFallback(Names other) {
      return new Names(first(local, other.local), first(english, other.english), first(chinese, other.chinese));
    }
  }

  private record Area(int level, Names names, Long labelNode, Long centreNode, List<Long> children) {}
  private record NodeLabel(Geometry anchor, Names names, String place, String capital) {}
  private record Scope(Map<Long, Long> parents, Set<Long> nodes) {}

  private final Map<Long, Area> areas = new ConcurrentHashMap<>();
  private final Map<Long, NodeLabel> nodes = new ConcurrentHashMap<>();
  private final Map<Long, Geometry> fallbackAnchors = new ConcurrentHashMap<>();
  private final Map<Long, Geometry> boundaries = new ConcurrentHashMap<>();
  private volatile Scope scope;

  @Override
  public String name() {
    return "Bangkok administrative place labels";
  }

  @Override
  public List<OsmRelationInfo> preprocessOsmRelation(OsmElement.Relation relation) {
    int level = (int) relation.getLong("admin_level");
    if (!relation.hasTag("boundary", "administrative") ||
      (relation.id() == BANGKOK ? level != 4 : level != 6 && level != 8)) {
      return null;
    }
    var members = relation.members();
    var children = members.stream().filter(m -> m.type() == OsmElement.Type.RELATION && "subarea".equals(m.role()))
      .map(OsmElement.Relation.Member::ref).toList();
    areas.put(relation.id(), new Area(level, new Names(relation), memberNode(members, "label"),
      memberNode(members, "admin_centre"), children));
    return null;
  }

  private static Long memberNode(List<OsmElement.Relation.Member> members, String role) {
    return members.stream().filter(m -> m.type() == OsmElement.Type.NODE && role.equals(m.role()))
      .map(OsmElement.Relation.Member::ref).findFirst().orElse(null);
  }

  private void collectAreas(Map<Long, Long> parents, long id, long parent, int level) {
    var area = areas.get(id);
    if (area == null || area.level != level || parents.putIfAbsent(id, parent) != null) {
      return;
    }
    if (level < 8) {
      for (long child : area.children) {
        collectAreas(parents, child, id, level + 2);
      }
    }
  }

  // OSM relation preprocessing completes before the second pass reads any nodes.
  private Scope scope() {
    var current = scope;
    if (current == null) {
      synchronized (this) {
        current = scope;
        if (current == null) {
          var parents = new HashMap<Long, Long>();
          var labelNodes = new HashSet<Long>();
          collectAreas(parents, BANGKOK, 0, 4);
          areas.values().forEach(area -> {
            if (area.labelNode != null) labelNodes.add(area.labelNode);
            if (area.centreNode != null) labelNodes.add(area.centreNode);
          });
          scope = current = new Scope(Map.copyOf(parents), Set.copyOf(labelNodes));
        }
      }
    }
    return current;
  }

  @Override
  public void processFeature(SourceFeature feature, FeatureCollector features) {
    if (!(feature instanceof OsmSourceFeature osm)) return;
    var element = osm.originalElement();
    try {
      if (element instanceof OsmElement.Node && scope().nodes.contains(feature.id())) {
        nodes.put(feature.id(), new NodeLabel(feature.worldGeometry(), new Names(feature), feature.getString("place"),
          feature.getString("capital")));
      } else if (element instanceof OsmElement.Relation && feature.canBePolygon()) {
        processBoundary(feature);
      }
    } catch (GeometryException error) {
      error.log("Error finding administrative label point for " + feature.id());
    }
  }

  private void processBoundary(SourceFeature feature) throws GeometryException {
    long id = feature.id();
    var area = areas.get(id);
    if (area == null) return;
    boolean linked = scope().parents.containsKey(id);
    if ((area.level == 6 && linked) || (area.level == 8 && !linked)) {
      var polygon = feature.validatedPolygon();
      if (!polygon.isEmpty() && SEARCH_AREA.intersects(polygon.getEnvelopeInternal())) boundaries.put(id, polygon);
    }
    if (linked && anchorNode(area) == null) {
      var anchor = feature.pointOnSurface();
      if (!anchor.isEmpty()) fallbackAnchors.put(id, anchor);
    }
  }

  private Map<Long, Long> resolveParents() {
    var parents = new HashMap<>(scope().parents);
    var districts = parents.keySet().stream().filter(id -> areas.get(id).level == 6 && boundaries.containsKey(id))
      .sorted().toList();
    for (var entry : boundaries.entrySet()) {
      long id = entry.getKey();
      if (parents.containsKey(id)) continue;
      var child = entry.getValue();
      var anchor = child.getInteriorPoint();
      for (long district : districts) {
        var parent = boundaries.get(district);
        if (!parent.getEnvelopeInternal().covers(anchor.getCoordinate())) continue;
        try {
          if (parent.covers(anchor) && parent.intersection(child).getArea() >= child.getArea() * 0.98) {
            parents.put(id, district);
            fallbackAnchors.put(id, anchor);
            break;
          }
        } catch (TopologyException ignored) {
          // Keep a subdistrict unassigned if its containment cannot be verified.
        }
      }
    }
    return parents;
  }

  private Long anchorNode(Area area) {
    // Bangkok's national capital point is the relation's admin_centre.
    if (area.level == 4 && area.centreNode != null && nodes.containsKey(area.centreNode)) return area.centreNode;
    if (area.labelNode != null && nodes.containsKey(area.labelNode)) return area.labelNode;
    return area.centreNode != null && nodes.containsKey(area.centreNode) ? area.centreNode : null;
  }

  @Override
  public void finish(String source, FeatureCollector.Factory factory, Consumer<FeatureCollector.Feature> next) {
    resolveParents().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
      long id = entry.getKey();
      var area = areas.get(id);
      var labelId = anchorNode(area);
      var node = labelId == null ? null : nodes.get(labelId);
      var anchor = node == null ? fallbackAnchors.get(id) : node.anchor;
      if (anchor == null) return;
      var names = node == null ? area.names : area.level == 4 ? node.names.withFallback(area.names) :
        area.names.withFallback(node.names);
      if (first(names.local, first(names.english, names.chinese)) == null) return;
      var zooms = switch (area.level) {
        case 4 -> List.of(9, 13, 16);
        case 6 -> List.of(13, 16);
        default -> List.of(16);
      };
      var label = factory.get(SimpleFeature.fromWorldGeometry(anchor, id)).point(LAYER)
        .setAttr("name", names.local).setAttr("name:en", names.english).setAttr("name:zh", names.chinese)
        .setAttr("adminLevel", area.level).setAttr("adminOsmId", id)
        .setAttr("parentOsmId", entry.getValue() == 0 ? null : entry.getValue())
        .setAttr("osmId", labelId == null ? id : labelId).setAttr("osmType", node == null ? 2 : 0)
        .setAttr("place", node == null ? null : node.place).setAttr("capital", node == null ? null : node.capital)
        .setZoomRange(zooms.getFirst(), 16).setZoomLevels(zooms).setBufferPixels(0);
      next.accept(label);
    });
  }

  private static String first(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  public static void main(String[] args) throws Exception {
    Planetiler.create(Arguments.fromArgsOrConfigFile(args))
      .setProfile(new BangkokPlaceLabels())
      .addOsmSource("osm", Path.of("data", "sources", "thailand.osm.pbf"))
      .setOutput(Path.of("data", "bangkok-place-labels.mbtiles"))
      .run();
  }
}
