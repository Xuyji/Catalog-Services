package com.musicdata.catalog.repository;

import com.musicdata.catalog.model.TrackByIsrc;
import org.springframework.data.cassandra.repository.CassandraRepository;

public interface TrackByIsrcRepository extends CassandraRepository<TrackByIsrc, String> {}
