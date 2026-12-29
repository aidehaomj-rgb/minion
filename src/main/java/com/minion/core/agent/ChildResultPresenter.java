package com.minion.core.agent;

/** 把成果清单压成一行出处摘要（只读展示用）：站点 · 类型 · 行数 · 完整/部分 · 子任务/尝试。 */
public final class ChildResultPresenter {
    private ChildResultPresenter(){}
    /** 没有清单也没有问题时返回 null；清单未被采纳时如实写明原因，不把未核对的清单当成成果。 */
    public static String line(ChildArtifactManifest manifest,String problem){
        if(manifest==null&&problem==null)return null;
        if(manifest==null||problem!=null)return "成果清单未采纳："+(problem==null?"清单为空":problem);
        String rows="table".equals(manifest.kind)?manifest.rowCount+" 行":"—";
        String site=manifest.siteId==null||manifest.siteId.trim().isEmpty()?"未注明站点":manifest.siteId;
        return site+" · "+manifest.kind+" · "+rows+" · "+manifest.status
                +(manifest.truncated?"（已截断）":"")+" · "+manifest.childId+"/"+manifest.attempt;
    }
    public static String line(ChildTaskCoordinator.Record record){
        return record==null?null:line(record.artifactManifest,record.artifactProblem);
    }
}
