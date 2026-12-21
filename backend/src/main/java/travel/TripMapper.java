package travel;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.*;

@Mapper
interface TripMapper extends BaseMapper<TripRecord> {
    @Insert("""
        INSERT INTO bingo_history.trip_revision(trip_id,version,plan)
        VALUES(#{id},#{version},CAST(#{plan} AS jsonb))
        """)
    int insertRevision(String id,int version,String plan);

    @Select("""
        SELECT r.plan::text FROM bingo_history.trip_revision r
        JOIN bingo_history.trip_plan p ON p.id=r.trip_id
        WHERE p.owner_key=#{owner} AND p.id=#{id} AND r.version=#{version}
        """)
    String snapshot(String owner,String id,int version);

    @Update("""
        UPDATE bingo_history.trip_plan SET version=version+1, updated_at=clock_timestamp()
        WHERE owner_key=#{owner} AND id=#{id} AND version=#{version}
        """)
    int advance(String owner,String id,int version);

    @Delete("""
        DELETE FROM bingo_history.trip_plan WHERE owner_key=#{owner} AND id=#{id} AND version=#{version}
        """)
    int remove(String owner,String id,int version);

    @Select("SELECT revision FROM bingo_history.agent_memory WHERE owner_key=#{owner}")
    String memoryRevision(String owner);

    @Select("SELECT preferences::text FROM bingo_history.agent_memory WHERE owner_key=#{owner} AND revision=#{revision}")
    String preferences(String owner,String revision);

    @Insert("""
        INSERT INTO bingo_history.agent_memory(owner_key,revision,preferences)
        VALUES(#{owner},#{revision},CAST(#{preferences} AS jsonb))
        ON CONFLICT(owner_key) DO UPDATE
        SET preferences=excluded.preferences, revision=excluded.revision, updated_at=clock_timestamp()
        """)
    int remember(String owner,String revision,String preferences);

    @Delete("DELETE FROM bingo_history.agent_memory WHERE owner_key=#{owner}")
    int forget(String owner);
}
