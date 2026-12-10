package me.cortex.voxy.common.world;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.util.TrackedObject;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyInstance;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class WorldEngine {
    public static final int MAX_LOD_LAYER = 4;

    public static final int UPDATE_TYPE_BLOCK_BIT = 1;
    public static final int UPDATE_TYPE_CHILD_EXISTENCE_BIT = 2;
    public static final int UPDATE_TYPE_DONT_SAVE = 4;
    public static final int DEFAULT_UPDATE_FLAGS = UPDATE_TYPE_BLOCK_BIT | UPDATE_TYPE_CHILD_EXISTENCE_BIT;

    public interface ISectionChangeCallback {void accept(WorldSection section, int updateFlags, int neighborMsk);}
    public interface ISectionSaveCallback {boolean save(WorldEngine engine, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired);}

    private final TrackedObject thisTracker = TrackedObject.createTrackedObject(this);

    //Load-bearing for VSS, which reaches this field by reflection (MethodHandles findGetter on this
    //class, by this name, typed exactly SectionStorage) to reach the LOD store. Renaming it, changing
    //its declared type, or moving SectionStorage to another package breaks that lookup - and VSS
    //catches the failure and logs it at DEBUG, so the only symptom is that its presence index goes
    //dead: every join re-downloads the full LOD set, and its verification retry loop spins at 1Hz
    //forever. The same catch covers two Class.forName calls and the exact return type of
    //WorldIdentifier.ofEngineNullable, so all four have to move together or not at all.
    public final SectionStorage storage;
    private final Mapper mapper;
    private final ActiveSectionTracker sectionTracker;
    private volatile ISectionChangeCallback dirtyCallback;
    private ISectionSaveCallback saveCallback;
    private final Object closeLock = new Object();
    volatile boolean isLive = true;

    public void setDirtyCallback(ISectionChangeCallback callback) {
        this.dirtyCallback = callback;
    }

    public void setSaveCallback(ISectionSaveCallback callback) {
        this.saveCallback = callback;
    }

    public Mapper getMapper() {return this.mapper;}

    private final me.cortex.voxy.common.world.other.BeaconIndex beaconIndex;
    public me.cortex.voxy.common.world.other.BeaconIndex getBeaconIndex() {return this.beaconIndex;}
    public boolean isLive() {return this.isLive;}

    public final @Nullable VoxyInstance instanceIn;
    private final AtomicInteger refCount = new AtomicInteger();
    volatile long lastActiveTime = System.currentTimeMillis();//Time in millis the world was last "active" i.e. had a total ref count or active section count of != 0

    public WorldEngine(SectionStorage storage) {
        this(storage, null);
    }

    public WorldEngine(SectionStorage storage, @Nullable VoxyInstance instance) {
        this.instanceIn = instance;

        int cacheSize = 1024;
        if (Runtime.getRuntime().maxMemory()>=(1L<<32)-(200L<<20)) {
            cacheSize = 2048;
        }

        this.storage = storage;
        this.mapper = new Mapper(this.storage);
        this.beaconIndex = new me.cortex.voxy.common.world.other.BeaconIndex(this.storage);
        //5 cache size bits means that the section tracker has 32 separate maps that it uses
        this.sectionTracker = new ActiveSectionTracker(6, storage::loadSection, cacheSize, this);
    }

    //See ActiveSectionTracker.acquireIfCached - safe from the render thread, misses instead of loading
    public WorldSection acquireIfCached(int lvl, int x, int y, int z) {
        if (!this.isLive) return null;
        return this.sectionTracker.acquireIfCached(getWorldSectionId(lvl, x, y, z));
    }

    public WorldSection acquireIfExists(int lvl, int x, int y, int z) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(lvl, x, y, z, true);
    }

    public WorldSection acquire(int lvl, int x, int y, int z) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(lvl, x, y, z, false);
    }

    public WorldSection acquire(long pos) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(pos, false);
    }

    public WorldSection acquireIfExists(long pos) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(pos, true);
    }

    public static final int POS_FORMAT_VERSION = 1;

    //TODO: Fixme/optimize, cause as the lvl gets higher, the size of x,y,z gets smaller so i can dynamically compact the format
    // depending on the lvl, which should optimize colisions and whatnot
    public static long getWorldSectionId(int lvl, int x, int y, int z) {
        return ((long)lvl<<60)|((long)(y&0xFF)<<52)|((long)(z&((1<<24)-1))<<28)|((long)(x&((1<<24)-1))<<4);//NOTE: 4 bits spare for whatever
    }

    public static int getLevel(long id) {
        return (int) ((id>>60)&0xf);
    }
    public static int getX(long id) {
        return (int) ((id<<36)>>40);
    }

    public static int getY(long id) {
        return (int) ((id<<4)>>56);
    }

    public static int getZ(long id) {
        return (int) ((id<<12)>>40);
    }

    public static String pprintPos(long pos) {
        return getLevel(pos)+"@["+getX(pos)+", "+getY(pos)+", " + getZ(pos)+"]";
    }

    //Marks a section as dirty, enqueuing it for saving and or render data rebuilding
    public void markDirty(WorldSection section) {
        this.markDirty(section, DEFAULT_UPDATE_FLAGS, 0);
    }

    public void markDirty(WorldSection section, int changeState, int neighborMsk) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        if (section.tracker != this.sectionTracker) {
            throw new IllegalStateException("Section is not from here");
        }
        var callback = this.dirtyCallback;
        if (callback != null) {
            callback.accept(section, changeState, neighborMsk);
        }
        if ((changeState&UPDATE_TYPE_DONT_SAVE)==0) {
            section.markDirty();
        }
    }

    public void addDebugData(List<String> debug) {
        debug.add("ACC/SCC: " + this.sectionTracker.getLoadedCacheCount()+"/"+this.sectionTracker.getSecondaryCacheSize());//Active cache count, Secondary cache counts
    }

    public int getActiveSectionCount() {
        return this.sectionTracker.getLoadedCacheCount();
    }

    public int getSecondaryCacheCount() {
        return this.sectionTracker.getSecondaryCacheSize();
    }

    public void free() {
        if (!this.tryFreeIfUnused()) {
            throw new IllegalStateException("World is closed or still referenced");
        }
    }

    public boolean tryFreeIfUnused() {
        synchronized (this.closeLock) {
            if (!this.isLive || this.refCount.get() != 0 || this.sectionTracker.getLoadedCacheCount() != 0) {
                return false;
            }
            this.isLive = false;
        }

        try {
            this.sectionTracker.clearSecondaryCache();
        } catch (Exception e) {
            Logger.error(e);
        }

        this.thisTracker.free();
        try {this.mapper.close();} catch (Exception e) {Logger.error(e);}
        try {this.storage.flush();} catch (Exception e) {Logger.error(e);}
        //Shutdown in this order to preserve as much data as possible
        this.storage.close();
        return true;
    }

    // The tracker counts its new section before this check. Once admitted, that count prevents free.
    boolean canLoadSection() {
        synchronized (this.closeLock) {
            return this.isLive;
        }
    }

    public int getWorldRefCount() {
        return this.refCount.get();
    }

    private static final long TIMEOUT_MILLIS = 10_000;//10 second timeout (is to long? or to short??)
    public boolean isWorldUsed() {
        if (!this.isLive) throw new IllegalStateException();
        return this.refCount.get() != 0 || this.sectionTracker.getLoadedCacheCount() != 0;
    }

    public boolean isWorldIdle() {
        if (this.isWorldUsed()) {
            this.lastActiveTime = System.currentTimeMillis();//Force an update if is not active
            VarHandle.fullFence();
            return false;
        }
        return TIMEOUT_MILLIS<(System.currentTimeMillis()-this.lastActiveTime);
    }

    public void markActive() {
        if (!this.isLive) throw new IllegalStateException();
        this.lastActiveTime = System.currentTimeMillis();
    }

    public void acquireRef() {
        synchronized (this.closeLock) {
            if (!this.isLive) throw new IllegalStateException();
            this.refCount.incrementAndGet();
            this.lastActiveTime = System.currentTimeMillis();
        }
    }

    public void releaseRef() {
        if (!this.isLive) throw new IllegalStateException();
        if (this.refCount.decrementAndGet()<0) {
            throw new IllegalStateException("ref count less than 0");
        }
        //TODO: maybe dont need to tick the last active time?
        this.lastActiveTime = System.currentTimeMillis();
    }

    public boolean saveSection(WorldSection section) {
        return this.saveSection(section, false, false);
    }

    public boolean saveSection(WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        if (this.saveCallback != null) {
            return this.saveCallback.save(this, section, nonBlocking, sectionAlreadyAcquired);
        }
        return false;
    }
}
