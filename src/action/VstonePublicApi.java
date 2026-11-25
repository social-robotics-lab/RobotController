package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import jp.vstone.RobotLib.CCommUMotion;
import jp.vstone.RobotLib.CRobotMem;
import jp.vstone.RobotLib.CRobotMotion;
import jp.vstone.RobotLib.CRobotPose;
import jp.vstone.RobotLib.CSotaMotion;

/** Only this adapter knows VSTONE classes. Fake tests never instantiate it. */
final class VstonePublicApi implements VstoneMotionBackend.Api {
    private final RobotType type;
    private CRobotMem mem;
    private CRobotMotion motion;

    VstonePublicApi(RobotType type) { this.type = type; }

    @Override public boolean connect() {
        mem = new CRobotMem();
        motion = type == RobotType.COMMU ? new CCommUMotion(mem) : new CSotaMotion(mem);
        return mem.Connect();
    }

    @Override public boolean initialize() {
        return type == RobotType.COMMU ? ((CCommUMotion) motion).InitRobot_CommU() : ((CSotaMotion) motion).InitRobot_Sota();
    }

    @Override public void servoOn() { motion.ServoOn(); }
    @Override public void enableLipSync() { ((CCommUMotion) motion).LipSyncEnable(true); }

    @Override public boolean lock(String key, Kind kind, Byte[] ids) {
        return kind == Kind.SERVO ? motion.LockServoHandle(key, ids) : motion.LockLEDHandle(key, ids);
    }

    @Override public void unlock(String key, Kind kind, Byte[] ids) {
        if (kind == Kind.SERVO) motion.UnLockServoHandle(key, ids);
        else motion.UnLockLEDHandle(key, ids);
    }

    @Override public boolean play(String key, Kind kind, Byte[] ids, Short[] values, Short[] torque, int msec) {
        CRobotPose pose = new CRobotPose();
        if (kind == Kind.SERVO) {
            pose.SetPose(ids, values);
            if (torque != null) pose.SetTorque(ids, torque);
        } else {
            pose.SetLed(ids, values);
        }
        return motion.play(pose, msec, key);
    }

    @Override public Byte[] defaultIds() { return motion.getDefaultIDs(); }
    @Override public Short[] readPositions() { return motion.getReadpos(); }
    @Override public void awaitInitialMotion(int msec) throws InterruptedException { Thread.sleep(msec); }
}
