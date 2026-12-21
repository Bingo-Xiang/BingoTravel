package travel;

import com.baomidou.mybatisplus.annotation.*;
import java.time.LocalDate;
import java.time.OffsetDateTime;

@TableName("bingo_history.trip_plan")
public class TripRecord {
    @TableId(type=IdType.INPUT)
    public String id;
    public String ownerKey;
    public String city;
    public LocalDate startDate;
    public LocalDate endDate;
    public Integer version;
    public OffsetDateTime updatedAt;
}
