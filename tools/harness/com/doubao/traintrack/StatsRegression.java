package com.doubao.traintrack;

import java.util.ArrayList;
import java.util.List;

/** JVM-only synthetic regression cases. No device files are read. */
public final class StatsRegression {
    static void check(boolean ok,String msg) {
        if(!ok) throw new AssertionError(msg);
    }
    static List<TrackPoint> line(int seconds,int interval,float kmh) {
        List<TrackPoint> out=new ArrayList<>();
        for(long ms=0;ms<=1000L*seconds;ms+=interval) {
            double degrees=Math.toDegrees((ms/1000.0)*(kmh/3.6)/Geo.R);
            out.add(new TrackPoint(ms+10000,0,degrees,0,kmh/3.6f,90,4,false));
        }
        return out;
    }
    static TrackStats compute(List<TrackPoint> pts,String mode) {
        TrackStats stats=TrackStats.compute(pts,60000,mode);
        double sum=0;
        for(Segment s:stats.segments) {
            check(s.maxKmh<=stats.maxKmh,"segment peak");
            check(s.endTs>s.startTs,"empty segment");
            sum+=s.distance;
        }
        check(Math.abs(stats.distance-sum)<0.01,"segment sum");
        check(stats.estimatedDistance<=stats.distance,"estimate exceeds total");
        return stats;
    }
    public static void main(String[] args) {
        for(int speed:new int[]{60,120,300,350,900}) {
            for(int interval:new int[]{200,500,1000,2000}) {
                List<TrackPoint> p=line(180,interval,speed);
                TrackStats stats=compute(p,speed>350?"plane":"train");
                check(Math.abs(stats.maxKmh-speed)<1,"peak "+speed+" "+interval+" got "+stats.maxKmh);
                check(Math.abs(stats.distance-speed*50)<2,"distance "+speed);
            }
        }
        List<TrackPoint> missing=line(180,1000,300);
        for(TrackPoint p:missing) p.speed=0;
        check(Math.abs(compute(missing,"train").maxKmh-300)<1,"no GPS speed");
        check(missing.get(20).speed==0,"mutated input");
        List<TrackPoint> data=line(240,1000,108);
        data.subList(60,119).clear();
        TrackStats gap=compute(data,"train");
        check(Math.abs(gap.estimatedDistance-1800)<1,"interpolation");
        check(Math.abs(gap.distance-7200)<1,"gap sum");
        List<TrackPoint> lost=line(600,1000,108);
        lost.subList(60,540).clear();
        check(compute(lost,"train").distance<4000,"unverified long crossing");
        List<TrackPoint> noise=line(180,1000,100);
        for(int i=20;i<60;i++) {
            TrackPoint p=noise.get(i);
            noise.add(new TrackPoint(p.ts,30,40,0,100,0,30,true));
        }
        check(Math.abs(compute(noise,"train").maxKmh-100)<1,"old predictions");
        check(compute(line(120,1000,0),"plane").stopCount()==0,"air stop");
        check(compute(line(45,1000,0),"car").stopCount()==1,"car dwell");
        check(compute(line(45,1000,0),"train").stopCount()==0,"train dwell");
        check(compute(line(120,1000,0),"train").stopCount()==1,"train stop");
        System.out.println("PASS speed, distance, gaps, duplicates, immutability, stops, segments");
    }
}
