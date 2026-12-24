package com.minion.core.tools.browser;
public final class BrowserDiagnostics {
 private static final int CAPACITY=128; private final long[] received=new long[CAPACITY]; private final long[] delivered=new long[CAPACITY]; private int next,size; private long frameCount,ackCount,deliveredCount,uiDisplayCount,droppedByLimit; private long lastFrameToDisplayMs=-1,lastDeliverToDisplayMs=-1;
 public synchronized void recordFrameReceived(long now){received[next]=now;delivered[next]=0;next=(next+1)%CAPACITY;if(size<CAPACITY)size++;frameCount++;}
 public synchronized void recordAck(){ackCount++;} public synchronized void recordDelivered(long now){deliveredCount++;if(size>0)delivered[(next-1+CAPACITY)%CAPACITY]=now;} public synchronized void recordDroppedByLimit(){droppedByLimit++;}
 public synchronized void recordUiDisplayed(long now){uiDisplayCount++;if(size==0)return;int i=(next-1+CAPACITY)%CAPACITY;if(received[i]>0)lastFrameToDisplayMs=Math.max(0,now-received[i]);if(delivered[i]>0)lastDeliverToDisplayMs=Math.max(0,now-delivered[i]);}
 public synchronized Snapshot snapshot(){return new Snapshot(frameCount,ackCount,deliveredCount,uiDisplayCount,droppedByLimit,lastFrameToDisplayMs,lastDeliverToDisplayMs);}
 public static final class Snapshot { public final long frameCount,ackCount,deliveredCount,uiDisplayCount,droppedByLimit,lastFrameToDisplayMs,lastDeliverToDisplayMs; private Snapshot(long f,long a,long d,long u,long x,long fd,long dd){frameCount=f;ackCount=a;deliveredCount=d;uiDisplayCount=u;droppedByLimit=x;lastFrameToDisplayMs=fd;lastDeliverToDisplayMs=dd;} }
}
