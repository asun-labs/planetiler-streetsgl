package com.onthegomap.planetiler.examples;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import com.onthegomap.planetiler.examples.BuildingGroups.Face;
import com.onthegomap.planetiler.examples.BuildingGroups.Member;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;

/** Disk-backed pass over whole geometries. Never split a relation or competing outline set at a tile edge. */
final class BuildingStage implements AutoCloseable {
  private static final Gson JSON = new GsonBuilder()
    .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();
  private static final java.lang.reflect.Type TAGS = new TypeToken<Map<String,Object>>() {}.getType();
  private record Relation(String name, List<Member> members) {}
  private final Path file;
  private final Connection db;
  private final PreparedStatement addFace, addRelation, link;
  private final WKBWriter writer = new WKBWriter();
  private final WKBReader reader = new WKBReader();

  BuildingStage(Path dir) throws Exception {
    Files.createDirectories(dir);
    file = Files.createTempFile(dir, "building-stage-", ".sqlite");
    db = DriverManager.getConnection("jdbc:sqlite:" + file);
    try (var sql = db.createStatement()) {
      // Only scratch data. The published index uses a separate transactional connection.
      sql.execute("pragma journal_mode=off");
      sql.execute("pragma synchronous=off");
      sql.execute("pragma cache_size=-65536");
      sql.execute("pragma temp_store=file");
      db.setAutoCommit(false);
      sql.execute("create table faces(ref text unique,fid integer,part integer,x0 real,x1 real,y0 real,y1 real,shape blob,tags text)");
      sql.execute("create table relations(ref text primary key,body text)");
      sql.execute("create table edges(a text,b text,primary key(a,b)) without rowid");
      addFace = db.prepareStatement("insert into faces values(?,?,?,?,?,?,?,?,?)");
      addRelation = db.prepareStatement("insert into relations values(?,?)");
      link = db.prepareStatement("insert or ignore into edges values(?,?)");
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  // Planetiler calls both OSM passes from multiple workers.
  synchronized void put(Face face) throws SQLException {
    var box = face.shape().getEnvelopeInternal();
    addFace.setString(1, face.key());
    addFace.setLong(2, face.id());
    addFace.setBoolean(3, face.part());
    addFace.setDouble(4, box.getMinX());
    addFace.setDouble(5, box.getMaxX());
    addFace.setDouble(6, box.getMinY());
    addFace.setDouble(7, box.getMaxY());
    addFace.setBytes(8, writer.write(face.shape()));
    addFace.setString(9, JSON.toJson(face.tags()));
    addFace.executeUpdate();
  }

  synchronized void relation(String id, String name, List<Member> members) throws SQLException {
    // Prefix the graph node so that an OSM relation used as a face stays distinct.
    String node = "g" + id;
    addRelation.setString(1, node);
    addRelation.setString(2, JSON.toJson(new Relation(name, members)));
    addRelation.executeUpdate();
    for (var m : members) {
      link.setString(1, node);
      link.setString(2, m.key());
      link.executeUpdate();
    }
  }

  private Face face(ResultSet row) throws Exception {
    return new Face(row.getString("ref"), row.getLong("fid"), reader.read(row.getBytes("shape")),
      JSON.fromJson(row.getString("tags"), TAGS));
  }

  @FunctionalInterface
  interface Sink {
    void accept(BuildingGroups groups) throws Exception;
  }

  void resolve(int batchSize, Sink sink) throws Exception {
    var faces = new HashMap<String,Face>();
    var relations = new HashMap<String,List<Member>>();
    var names = new HashMap<String,String>();
    try (var sql = db.createStatement()) {
      // Only unclaimed parts need a spatial search. R-tree hits are candidates,
      // not assignments. BuildingGroups still tests the original double-precision geometry.
      sql.execute("insert or ignore into edges select b,a from edges where a like 'g%'");
      sql.execute("create virtual table parts using rtree(id,x0,x1,y0,y1)");
      sql.execute("""
        insert into parts select rowid,x0,x1,y0,y1 from faces f
        where part=1 and not exists (select 1 from edges where a=f.ref)
        """);
      sql.execute("""
        insert or ignore into edges
        select f.ref,p.ref from faces f cross join parts b cross join faces p
        where f.part=0 and b.x0<f.x1 and b.x1>f.x0 and b.y0<f.y1 and b.y1>f.y0 and p.rowid=b.id
        """);
      sql.execute("insert or ignore into edges select b,a from edges where b not like 'g%' and a not like 'g%'");
      db.commit();
      try (var rows = sql.executeQuery("""
        select ref,fid,shape,tags from faces f where not exists(select 1 from edges where a=f.ref)
        """)) {
        while (rows.next()) {
          Face f = face(rows);
          faces.put(f.key(), f);
          if (faces.size() >= batchSize) flush(faces, relations, names, sink);
        }
      }
      flush(faces, relations, names, sink);
    }
    try (var seed = db.prepareStatement("select a from edges limit 1");
         var adjacent = db.prepareStatement("select b from edges where a=?");
         var remove = db.prepareStatement("delete from edges where a=?");
         var findFace = db.prepareStatement("select ref,fid,shape,tags from faces where ref=?");
         var findRelation = db.prepareStatement("select body from relations where ref=?")) {
      var queue = new ArrayDeque<String>();
      var seen = new HashSet<String>();
      while (true) {
        try (var row = seed.executeQuery()) {
          if (!row.next()) break;
          queue.add(row.getString(1));
        }
        seen.clear();
        while (!queue.isEmpty()) {
          var key = queue.remove();
          if (!seen.add(key)) continue;
          adjacent.setString(1, key);
          try (var rows = adjacent.executeQuery()) {
            while (rows.next()) queue.add(rows.getString(1));
          }
          remove.setString(1, key);
          remove.executeUpdate();
          if (key.startsWith("g")) {
            findRelation.setString(1, key);
            try (var row = findRelation.executeQuery()) {
              if (!row.next()) throw new IllegalStateException("Missing relation " + key);
              Relation r = JSON.fromJson(row.getString(1), Relation.class);
              relations.put(key.substring(1), r.members());
              if (r.name() != null) names.put(key.substring(1), r.name());
            }
          } else {
            findFace.setString(1, key);
            try (var row = findFace.executeQuery()) {
              if (row.next()) faces.put(key, face(row));
            }
          }
        }
        // Flush only between connected components, even for very large landmarks.
        if (faces.size()+relations.size() >= batchSize) flush(faces, relations, names, sink);
      }
      flush(faces, relations, names, sink);
    }
  }

  private static void flush(Map<String,Face> faces, Map<String,List<Member>> relations, Map<String,String> names,
    Sink sink) throws Exception {
    if (!faces.isEmpty()) {
      var resolved = new BuildingGroups(faces, relations);
      for (var group : resolved.groups.values()) {
        if ("relation".equals(group.source()) && names.containsKey(group.id())) {
          group.outline().tags().putIfAbsent("name", names.get(group.id()));
        } else if ("unresolved".equals(group.source())) {
          var tags = group.outline().tags();
          tags.remove("buildingRelationId");
          tags.remove("buildingOutlineId");
          tags.remove("buildingOutlineType");
        }
      }
      sink.accept(resolved);
    }
    faces.clear();
    relations.clear();
    names.clear();
  }

  @Override public void close() throws Exception {
    try (db) { db.rollback(); }
    finally { Files.deleteIfExists(file); }
  }
}
