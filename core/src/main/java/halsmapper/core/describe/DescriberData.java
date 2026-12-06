package halsmapper.core.describe;

/** The describer's mod data: sizes and tiers, what catches the eye, and what floors and walls are called. */
public final class DescriberData {
    public final DescriberConfig config;
    public final Eyecatch eyecatch;
    public final Materials materials;

    public DescriberData(DescriberConfig config, Eyecatch eyecatch, Materials materials) {
        this.config = config;
        this.eyecatch = eyecatch;
        this.materials = materials;
    }

    /** Default sizes, nothing that catches the eye, every block called by its own name. */
    public static DescriberData none() {
        return new DescriberData(DescriberConfig.defaults(), new Eyecatch(), new Materials());
    }
}
