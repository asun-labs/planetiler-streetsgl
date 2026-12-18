package com.onthegomap.planetiler.examples;

import static com.onthegomap.planetiler.TestUtils.newPoint;
import static com.onthegomap.planetiler.TestUtils.newPolygon;
import static com.onthegomap.planetiler.TestUtils.processSourceFeature;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.reader.SimpleFeature;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Point;

class StreetsPoiTest {
  private final StreetsProfile pois = new StreetsProfile(StreetsProfile.Output.POIS, null);

  @Test
  void unnamedToiletKeepsItsCategoryAndHasNoText() {
    var feature = SimpleFeature.create(newPoint(100.54, 13.73), Map.of("amenity", "toilets"));
    var label = processSourceFeature(feature, pois).getFirst();
    assertEquals("poi_labels", label.getLayer());
    assertEquals(Map.of("category", "toilets", "osmKey", "amenity", "osmValue", "toilets"), label.getAttrsAtZoom(16));
    assertEquals(List.of(16), label.getZoomLevels());
    assertInstanceOf(Point.class, label.getGeometry());
  }

  @Test
  void namedPolygonsUseTheirOsmClassificationAndAnInteriorAnchor() throws Exception {
    var polygon = newPolygon(100.54, 13.73, 100.55, 13.73, 100.55, 13.74, 100.54, 13.74, 100.54, 13.73);
    var feature = SimpleFeature.create(polygon, Map.of("amenity", "library", "building", "hotel", "name", "Library"));
    var label = processSourceFeature(feature, pois).getFirst();
    assertEquals("library", label.getAttrsAtZoom(16).get("category"));
    assertEquals("Library", label.getAttrsAtZoom(16).get("name"));
    assertTrue(feature.worldGeometry().contains(label.getGeometry()));
  }

  @Test
  void undergroundStationHasOverviewAndDetailLabels() {
    var feature = SimpleFeature.create(newPoint(100.54, 13.73), Map.of("railway", "station", "station", "subway",
      "layer", "-2", "name:en", "Lumphini", "public_transport", "station"));
    var label = processSourceFeature(feature, new StreetsProfile()).getFirst();
    assertEquals("railway", label.getAttrsAtZoom(13).get("osmKey"));
    assertEquals("Lumphini", label.getAttrsAtZoom(13).get("name"));
    assertEquals(List.of(13, 16), label.getZoomLevels());
  }

  @Test
  void busPlatformUsesItsExplicitModeAndGenericBuildingDoesNotBecomePoi() {
    var point = newPoint(100.54, 13.73);
    var platform = SimpleFeature.create(point, Map.of("public_transport", "platform", "bus", "yes"));
    var label = processSourceFeature(platform, pois).getFirst();
    assertEquals("bus_stop", label.getAttrsAtZoom(16).get("category"));
    assertTrue(processSourceFeature(SimpleFeature.create(point, Map.of("public_transport", "platform")), pois).isEmpty());
    assertTrue(processSourceFeature(SimpleFeature.create(point, Map.of("building", "hospital", "name", "Hospital")),
      pois).isEmpty());
  }

  @Test
  void parkArchiveStaysSeparateAndPoiBoundsFilterAnchors() {
    var park = SimpleFeature.create(newPoint(100.54, 13.73), Map.of("leisure", "park", "name", "Lumphini Park"));
    var library = SimpleFeature.create(newPoint(100.54, 13.73), Map.of("amenity", "library", "name", "Library"));
    var parks = new StreetsProfile(StreetsProfile.Output.PARKS, null);
    assertEquals("park_labels", processSourceFeature(park, parks).getFirst().getLayer());
    assertTrue(processSourceFeature(library, parks).isEmpty());
    assertTrue(processSourceFeature(park, pois).isEmpty());
    assertFalse(processSourceFeature(library, new StreetsProfile(StreetsProfile.Output.POIS,
      new Envelope(100.53, 100.55, 13.72, 13.74))).isEmpty());
    assertTrue(processSourceFeature(library, new StreetsProfile(StreetsProfile.Output.POIS,
      new Envelope(100.55, 100.56, 13.73, 13.74))).isEmpty());
  }
}
