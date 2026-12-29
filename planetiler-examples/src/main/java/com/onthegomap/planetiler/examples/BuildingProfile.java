package com.onthegomap.planetiler.examples;

import com.onthegomap.planetiler.*;
import com.onthegomap.planetiler.geo.GeoUtils;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.reader.SimpleFeature;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.*;
import com.onthegomap.planetiler.examples.BuildingGroups.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.util.GeometryFixer;

/** Shares the normal OSM pass; only building geometry is deferred, never the other city layers. */
final class BuildingProfile implements AutoCloseable {
  private final FeatureCollector.Factory scratch;
  private final Envelope area;
  private final Path archive;
  private final Path temp;
  private volatile BuildingStage stage;
  private volatile Exception failure;
  private boolean completed;
  private Path index;

  BuildingProfile(FeatureCollector.Factory scratch, Envelope bounds, Path archive) {
    this.scratch = scratch;
    this.area = bounds == null ? null : GeoUtils.toWorldBounds(bounds);
    if (area != null) area.expandBy(2d / 65536);
    this.archive = archive;
    this.temp = scratch.config().tmpDir();
  }

  // Planetiler clears tmpdir just before reading sources, so open on first use.
  private BuildingStage stage() throws Exception {
    if (stage == null) synchronized (this) {
      if (stage == null) stage = new BuildingStage(temp);
    }
    return stage;
  }

  void relation(OsmElement.Relation relation) {
    try {
      stage().relation("r" + relation.id(), relation.getString("name"), relation.members().stream()
        .map(m -> new Member(switch (m.type()) {
          case WAY -> "w";
          case RELATION -> "r";
          default -> "n";
        } + m.ref(), Objects.toString(m.role(), ""))).toList());
    } catch (Exception e) {
      failure = e;
      throw new IllegalStateException("Cannot stage building relation " + relation.id(), e);
    }
  }

  void collect(StreetsProfile streets, SourceFeature f) {
    if(!f.canBePolygon()||!(f instanceof OsmSourceFeature osm))return;
    if(!f.hasTag("building")&&!f.hasTag("building:part")&&f.relationInfo(OsmRelationInfo.class).isEmpty())return;
    try {
      if(area!=null&&!area.intersects(f.worldGeometry().getEnvelopeInternal()))return;
      var collector=scratch.get(f);
      streets.collectBuilding(f,collector);
      for(var feature:collector){
        var shape=feature.getGeometry();
        if(!shape.isValid())shape=GeometryFixer.fix(shape);
        if(shape.isEmpty()||shape.getArea()<=0)return;
        String key=(osm.originalElement().type()==OsmElement.Type.WAY?"w":"r")+f.id();
        var tags=new TreeMap<>(feature.getAttrsAtZoom(16));
        for(String name:List.of("name:en","name:zh","addr:housename:en","addr:housename","addr:street","addr:housenumber")){
          if(f.hasTag(name))tags.put(name,f.getString(name));
        }
        if(tags.get("name")==null){
          for(String attr:List.of("name:zh","name:en","addr:housename:en","addr:housename")){
            if(tags.get(attr)!=null){tags.put("name",tags.get(attr));break;}
          }
        }
        if(StreetsUtils.isUnderground(f))tags.put("underground",true);
        stage().put(new Face(key,feature.getId(),shape,tags));
      }
    } catch (GeometryException e) {
      e.log("Cannot read building polygon " + f.id());
    } catch (Exception e) {
      failure = new IllegalStateException("Cannot stage building " + f.id(), e);
    }
  }

  void finish(FeatureCollector.Factory factory, Consumer<FeatureCollector.Feature> output) {
    try {
      if (failure != null) throw failure;
      if (archive != null) index = Files.createTempFile(temp, "building-index-", ".sqlite");
      BuildingStage.Sink render = groups -> render(groups, factory, output);
      if (index == null) stage().resolve(4096, render);
      else BuildingIndex.write(index, stage(), render);
      completed = true;
    } catch (Exception e) {
      failure = e;
      throw new IllegalStateException("Building assembly failed", e);
    } finally {
      closeStage();
    }
  }

  void check() {
    if (failure != null) throw new IllegalStateException("Building assembly failed", failure);
  }

  void publish() throws Exception {
    check();
    if (archive == null || !completed) return;
    BuildingIndex.finalizeArchive(archive, index);
    Files.move(index, archive.resolveSibling(archive.getFileName()+".sqlite"), StandardCopyOption.REPLACE_EXISTING);
    index = null;
  }

  private void closeStage() {
    if (stage == null) return;
    try {
      stage.close();
      stage = null;
    } catch (Exception e) {
      failure = e;
      throw new IllegalStateException("Could not close building staging database", e);
    }
  }

  @Override public void close() throws Exception {
    closeStage();
    if (index != null) Files.deleteIfExists(index);
  }

  private void render(BuildingGroups groups, FeatureCollector.Factory factory, Consumer<FeatureCollector.Feature> output) {
    Set<String> covered = new HashSet<>();
    for (var members : groups.relations.values()) {
      if (members.stream().anyMatch(m -> m.role().equals("part") && groups.owners.containsKey(m.key()))) {
        for (var m : members) if (m.role().equals("outline")) covered.add(m.key());
      }
    }
    for (var group : groups.groups.values()) {
      Face shell = group.outline();
      if (!shell.part()) emit(shell,group,true,factory,output);
      if (!group.parts().isEmpty()) {
        for (Face part : group.parts()) emit(part,group,false,factory,output);
      } else if (shell.part() || !covered.contains(shell.key())) {
        emit(shell,group,false,factory,output);
      }
    }
  }
  private void emit(Face f,Group group,boolean outline,FeatureCollector.Factory factory,Consumer<FeatureCollector.Feature> output){
    if(!outline&&Boolean.TRUE.equals(f.tags().get("underground")))return;
    var feature=factory.get(SimpleFeature.fromWorldGeometry(f.shape(),f.id()))
      .geometry(outline?"building_outlines":"buildings",f.shape()).setId(f.id())
      .putAttrs(f.tags()).setZoomRange(16,16).setMinPixelSize(0).setMinPixelSizeAtMaxZoom(0)
      .setPixelToleranceAtAllZooms(0).setBufferPixels(outline?4:f.part()?512:256)
      .setAttr("buildingId",group.id()).setAttr("associationSource",group.source());
    if(!group.parts().isEmpty()){
      var shell=group.outline();
      feature.setAttr("partCount",group.parts().size()).setAttr("hasParts",true)
        .setAttr("buildingName",group.name()).setAttr("buildingHeight",group.height())
        .setAttr("buildingOutlineId",shell.tags().get("osmId")).setAttr("buildingOutlineType",shell.tags().get("osmType"));
      if(outline&&group.height()!=null)feature.setAttr("height",group.height());
    }
    output.accept(feature);
  }
}
