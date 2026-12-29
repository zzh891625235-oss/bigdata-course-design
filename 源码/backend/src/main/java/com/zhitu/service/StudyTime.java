package com.zhitu.service;

/** Simulated start times. Union per learner/day; ignore passive events and clip at midnight. */
public final class StudyTime {
    private StudyTime() {}
    public static String contributions(String where) {
        return "SELECT user_id, event_time, GREATEST(0, finish_s-GREATEST(start_s,COALESCE(previous_end,0))) AS seconds_used FROM (" +
            "SELECT user_id, event_time, TIME_TO_SEC(TIME(event_time)) AS start_s, " +
            "LEAST(86400,TIME_TO_SEC(TIME(event_time))+duration) AS finish_s, " +
            "MAX(TIME_TO_SEC(TIME(event_time))+duration) OVER(PARTITION BY user_id,DATE(event_time) ORDER BY event_time,event_id ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS previous_end " +
            "FROM learning_behavior_event" + where + (where.trim().isEmpty() ? " WHERE " : " AND ") +
            "event_type IN ('COURSE_STUDY','QUIZ_SUBMIT') AND duration>0) intervals_by_day";
    }
    public static String total(String where) {
        return "SELECT COALESCE(SUM(seconds_used),0) FROM (" + contributions(where) + ") effective";
    }
    public static String recent(int days) {
        if(days<1 || days>365) throw new IllegalArgumentException("统计天数应为 1~365");
        return " WHERE user_id=? AND event_time <= NOW() AND event_time >= (SELECT DATE_SUB(DATE(MAX(event_time)), INTERVAL " + (days-1) + " DAY) FROM learning_behavior_event WHERE user_id=? AND event_time<=NOW())";
    }
}
