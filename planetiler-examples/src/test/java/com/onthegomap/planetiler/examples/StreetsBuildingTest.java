package com.onthegomap.planetiler.examples;

import static com.onthegomap.planetiler.TestUtils.newPolygon;

import static org.junit.jupiter.api.Assertions.*;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.config.PlanetilerConfig;
import com.onthegomap.planetiler.stats.Stats;
import com.onthegomap.planetiler.reader.SimpleFeature;
import java.util.ArrayList;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmReader;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StreetsBuildingTest {
  private final FeatureCollector.Factory factory = new FeatureCollector.Factory(PlanetilerConfig.defaults(), Stats.inMemory());

  private Map<String, Object> building(Map<String, Object> tags, String role) {
    var profile = new StreetsProfile();
    var result = new ArrayList<FeatureCollector.Feature>();
    var polygon = newPolygon(121.49, 31.24, 121.50, 31.24, 121.50, 31.25, 121.49, 31.24);
    List<OsmReader.RelationMember<OsmRelationInfo>> parents = List.of();
    if (role != null) {
      var relation = new OsmElement.Relation(7584460);
      relation.setTag("type", "building");
      relation.setTag("name", "Test tower");
      relation.members().add(new OsmElement.Relation.Member(OsmElement.Type.WAY, 40778038, "outline"));
      relation.members().add(new OsmElement.Relation.Member(OsmElement.Type.WAY, 123, "part"));
      var info = profile.preprocessOsmRelation(relation).getFirst();
      parents = List.of(new OsmReader.RelationMember<>(role, info));
      var other = role.equals("outline") ? "part" : "outline";
      var sibling = SimpleFeature.createFakeOsmFeature(polygon, Map.of("building","yes"), "osm", null,
        other.equals("outline") ? 40778038 : 123, List.of(new OsmReader.RelationMember<>(other, info)));
      profile.processFeature(sibling, factory.get(sibling));
    }
    long id = "outline".equals(role) ? 40778038 : 123;
    var source = SimpleFeature.createFakeOsmFeature(polygon, tags, "osm", null, id, parents);
    var immediate = factory.get(source);
    profile.processFeature(source, immediate);
    immediate.forEach(result::add);
    profile.finish("osm", factory, result::add);
    int size = result.size();
    profile.finish("water", factory, result::add);
    assertEquals(size, result.size());
    if (role != null) {
      assertEquals(1, result.stream().filter(f -> f.getLayer().equals("building_outlines")).count());
      assertEquals(1, result.stream().filter(f -> f.getLayer().equals("buildings")).count());
    }
    return result.stream().filter(f -> "buildings".equals(f.getLayer())).map(f -> f.getAttrsAtZoom(16))
      .filter(v -> ((Number)v.get("osmId")).longValue() == id).findFirst().orElse(Map.of());
  }

  @Test
  void relationOnlyPartRetainsIdentityAndElevation() {
    var tags = building(Map.of("area", "yes", "height", "280.9", "min_height", "269.1"), "part");
    assertEquals("r7584460", tags.get("buildingId"));
    assertEquals("Test tower", tags.get("buildingName"));
    assertEquals(1, tags.get("partCount"));
    assertEquals(true, tags.get("hasParts"));
    assertEquals("relation", tags.get("associationSource"));
    assertEquals(true, tags.get("isPart"));
    assertEquals("yes", tags.get("buildingPartType"));
    assertEquals(7584460L, tags.get("buildingRelationId"));
    assertEquals(40778038L, tags.get("buildingOutlineId"));
    assertEquals(1, ((Number) tags.get("buildingOutlineType")).intValue());
    assertEquals(269.1, tags.get("minHeight"));
    assertTrue(building(Map.of("building", "yes"), "outline").isEmpty());
  }

  @Test
  void independentPartAndNegativePartAreDistinct() {
    var roof = building(Map.of("building:part", "roof"), null);
    assertEquals("roof", roof.get("buildingPartType"));
    assertFalse(roof.containsKey("buildingRelationId"));
    var office = building(Map.of("building", "office", "building:part", "no", "wikidata", "Q123"), null);
    assertEquals(false, office.get("isPart"));
    assertEquals("office", office.get("buildingType"));
    assertEquals("Q123", office.get("wikidata"));
    assertFalse(office.containsKey("buildingPartType"));
  }
}
