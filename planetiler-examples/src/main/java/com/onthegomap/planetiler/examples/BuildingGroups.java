package com.onthegomap.planetiler.examples;

import java.util.*;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.index.strtree.STRtree;

/** Resolve on complete OSM faces, never on clipped tiles. A membership is not a render ID. */
final class BuildingGroups {
  record Face(String key, long id, Geometry shape, Map<String,Object> tags) {
    boolean part() { return Boolean.TRUE.equals(tags.get("isPart")); }
    String name() { return (String)tags.get("name"); }
    Double height() { return tags.get("height") instanceof Number n ? n.doubleValue() : null; }
  }
  record Member(String key, String role) {}
  record Group(String id, Face outline, List<Face> parts, String source) {
    String name() {
      if (outline.name() != null) return outline.name();
      var names = parts.stream().map(Face::name).filter(Objects::nonNull).distinct().limit(2).toList();
      return names.size() == 1 ? names.getFirst() : null;
    }
    Double height() {
      if (!parts.isEmpty() && parts.stream().allMatch(p -> p.height() != null)) {
        return parts.stream().mapToDouble(Face::height).max().orElseThrow();
      }
      return outline.height();
    }
  }
  final Map<String,Group> owners = new HashMap<>();
  final Map<String,Group> groups = new TreeMap<>();
  final Map<String,String> issues = new TreeMap<>();
  final Map<String,List<Member>> relations = new TreeMap<>();
  private final Set<String> referenced = new HashSet<>();

  private void assign(Group group) {
    groups.put(group.id,group);
    owners.put(group.outline.key,group);
    for (Face part:group.parts) owners.put(part.key,group);
  }

  BuildingGroups(Map<String,Face> faces, Map<String,List<Member>> input) {
    var uses = new HashMap<String,Integer>();
    input.forEach((id,members)->{
      if (members.stream().noneMatch(m->faces.containsKey(m.key))) return;
      relations.put(id,members);
      for (var m:members) {
        referenced.add(m.key);
        uses.merge(m.key,1,Integer::sum);
      }
    });
    relations.forEach((id,members)->{
      var shells = members.stream().filter(m->m.role.equals("outline")).toList();
      var parts = members.stream().filter(m->m.role.equals("part")).map(m->faces.get(m.key)).toList();
      var reasons = new ArrayList<String>();
      if (shells.size()!=1) reasons.add("outline-count");
      if (parts.isEmpty()) reasons.add("no-parts");
      if (members.stream().anyMatch(m->uses.get(m.key)>1)) reasons.add("shared-member");
      if (members.stream().anyMatch(m->!faces.containsKey(m.key))) reasons.add("missing-member");
      if (parts.stream().anyMatch(f->f!=null && !f.part())) reasons.add("part-tag-conflict");
      if (members.stream().anyMatch(m->!Set.of("part","outline").contains(m.role))) reasons.add("other-role");
      Face outline=shells.size()==1?faces.get(shells.getFirst().key):null;
      if (outline!=null && outline.part()) reasons.add("outline-is-part");
      if (outline!=null && parts.stream().anyMatch(f->f!=null && !outline.shape.intersects(f.shape)))
        reasons.add("disjoint-part");
      if (!reasons.isEmpty()) issues.put(id,String.join(",",reasons));
      else assign(new Group(id,outline,parts,"relation"));
    });

    // Do not turn a spatial hit into ownership when a relation already exists.
    STRtree index=new STRtree();
    for (Face f:faces.values()) if (!f.part()) index.insert(f.shape.getEnvelopeInternal(),f);
    index.build();
    var candidates=new TreeMap<String,List<Face>>();
    var ambiguous=new HashSet<String>();
    for (Face part:faces.values()) {
      if (!part.part() || referenced.contains(part.key)) continue;
      var matches=new ArrayList<Face>();
      var near=new ArrayList<String>();
      for (Object item:index.query(part.shape.getEnvelopeInternal())) {
        Face shell=(Face)item;
        if (shell.shape.covers(part.shape)) matches.add(shell);
        else if (shell.shape.getArea()>=part.shape.getArea()*.98 &&
            org.locationtech.jts.operation.overlayng.OverlayNGRobust.overlay(shell.shape,part.shape,
              org.locationtech.jts.operation.overlayng.OverlayNG.INTERSECTION).getArea()>=.98*part.shape.getArea())
          near.add(shell.key);
      }
      if (matches.size()!=1 || !near.isEmpty()) {
        var ids=new TreeSet<>(near);
        matches.forEach(shell->ids.add(shell.key));
        ambiguous.addAll(ids);
        issues.put(part.key,ids.isEmpty()?"orphan":"review-containment:"+String.join(";",ids));
        continue;
      }
      Face shell=matches.getFirst();
      if (referenced.contains(shell.key) || Set.of("roof","carport","canopy","bridge").contains(
          String.valueOf(shell.tags.get("buildingType")))) {
        issues.put(part.key,"reserved-outline:"+shell.key);
        continue;
      }
      candidates.computeIfAbsent(shell.key,k->new ArrayList<>()).add(part);
    }
    candidates.forEach((key,parts)->{
      Face shell=faces.get(key);
      parts.sort(Comparator.comparing(Face::key));
      var union=org.locationtech.jts.operation.overlayng.OverlayNGRobust.union(
        parts.stream().map(Face::shape).toList());
      // Partial coverage can mean a missing main volume, or a canopy on an ordinary building.
      if (ambiguous.contains(key) || union.getArea()<.90*shell.shape.getArea() ||
          parts.stream().allMatch(f->Set.of("roof","canopy","carport","bridge","balcony","steps")
            .contains(String.valueOf(f.tags.get("buildingPartType")))) ||
          parts.stream().map(Face::name).filter(Objects::nonNull).distinct().count()>1) {
        parts.forEach(f->issues.put(f.key,"review-outline:"+key));
      } else assign(new Group(key,shell,List.copyOf(parts),"containment"));
    });
    for (Face f:faces.values()) if (!owners.containsKey(f.key)) {
      assign(new Group(f.key,f,List.of(),f.part()||referenced.contains(f.key)?"unresolved":"standalone"));
    }
  }
}
