package com.onthegomap.planetiler.examples;

import static com.onthegomap.planetiler.TestUtils.newPolygon;
import static com.onthegomap.planetiler.TestUtils.processSourceFeature;
import static org.junit.jupiter.api.Assertions.*;

import com.onthegomap.planetiler.reader.SimpleFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmReader;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StreetsBuildingTest {
  private final StreetsProfile profile = new StreetsProfile();

  private Map<String, Object> building(Map<String, Object> tags, String role) {
    var relation = new OsmElement.Relation(7584460);
    relation.setTag("type", "building");
    relation.members().add(new OsmElement.Relation.Member(OsmElement.Type.WAY, 40778038, "outline"));
    var info = profile.preprocessOsmRelation(relation).getFirst();
    List<OsmReader.RelationMember<OsmRelationInfo>> parents =
      role == null ? List.of() : List.of(new OsmReader.RelationMember<>(role, info));
    var polygon = newPolygon(121.49, 31.24, 121.50, 31.24, 121.50, 31.25, 121.49, 31.24);
    var source = SimpleFeature.createFakeOsmFeature(polygon, tags, "osm", null, 123, parents);
    return processSourceFeature(source, profile).stream().filter(f -> "buildings".equals(f.getLayer()))
      .map(f -> f.getAttrsAtZoom(16)).findFirst().orElse(Map.of());
  }

  @Test
  void relationOnlyPartRetainsIdentityAndElevation() {
    var tags = building(Map.of("area", "yes", "height", "280.9", "min_height", "269.1"), "part");
    assertEquals(true, tags.get("isPart"));
    assertEquals("yes", tags.get("buildingPartType"));
    assertEquals(7584460L, tags.get("buildingRelationId"));
    assertEquals(40778038L, tags.get("buildingOutlineId"));
    assertEquals(1, tags.get("buildingOutlineType"));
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
