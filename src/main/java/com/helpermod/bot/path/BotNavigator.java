package com.helpermod.bot.path;

import com.helpermod.bot.BotEquipmentHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * وحدة ملاحة مشتركة وموحدة تستخدم خوارزمية A* المحسنة لوضع الاتباع والقتال والهروب:
 * - تفتح الأبواب والبوابات استباقياً قبل الاصطدام بها
 * - تمنع السقوط في الحفر والمخاطر وقص الزوايا الضيقة
 * - تمنع الاندفاع في خط مستقيم عند تعذر وجود مسار سالك
 */
@SuppressWarnings("unused")
public class BotNavigator {

    public enum NavResult {
        ARRIVED,
        MOVING,
        BLOCKED_UNREACHABLE
    }

    private enum DoorHandlingState {
        NONE,
        STEPPING_THROUGH,
        TURNING_AND_CLOSING,
        CONFIRMING
    }

    private final List<BlockPos> currentPath = new ArrayList<>();
    private BlockPos lastGoalPos = null;
    private int pathRecalcCooldown = 0;
    private int doorInteractCooldown = 0;
    private int jumpCooldown = 0;
    private boolean lastStepBlockedUnreachable = false;

    // دورة فتح وإغلاق الأبواب وبوابات السياج تلقائياً بعد العبور
    private DoorHandlingState doorState = DoorHandlingState.NONE;
    private BlockPos activeDoorPos = null;
    private Vec3 activeDoorEntryPos = null;
    private BlockPos lastClosedDoorPos = null;
    private int doorStateTicks = 0;
    private int doorConfirmTicks = 0;

    // كاشف التعثر بنافذة زمنية (10 تكات) لمنع التصفير بسبب التذبذب الطفيف عند الحواف
    private Vec3 stuckWindowAnchorPos = null;
    private int stuckWindowTicks = 0;
    private int stuckStages = 0;
    private int strafeTicks = 0;
    private boolean strafeRight = true;

    // حالة استعادة الهواء والتنفس تحت الماء عند انخفاض الأكسجين
    private boolean recoveringAir = false;
    private final List<BlockPos> airEscapePath = new ArrayList<>();
    private int airEscapeRecalcCooldown = 0;
    private int airRiseStuckTicks = 0;
    private double lastAirRecoveryY = Double.NaN;

    // توجيه المراحل المتدرجة للأهداف البعيدة (> 24 بلوكة مثل 200+ بلوكة) لتجنب استهلاك عقد A* أو تخطي الشانكات
    private Vec3 longRangeWaypoint = null;
    private Vec3 longRangeDestAnchor = null;
    private int longRangeWaypointTicks = 0;
    private int longRangeFlankIndex = 0;

    // توجيه مصاعد الماء (Water Elevators) للأهداف المرتفعة جداً (مثل قائد أعلى بـ 100 بلوكة في السماء)
    private BlockPos activeElevatorColumn = null;
    private int activeElevatorTopY = 0;
    private int elevatorScanCooldown = 0;

    public List<BlockPos> getCurrentPath() {
        return Collections.unmodifiableList(currentPath);
    }

    public boolean isBusyClosingDoor() {
        return doorState == DoorHandlingState.TURNING_AND_CLOSING || doorState == DoorHandlingState.CONFIRMING;
    }

    public boolean didLastStepFailUnreachable() {
        return lastStepBlockedUnreachable;
    }

    public void resetDoorState(Minecraft client) {
        activeDoorPos = null;
        activeDoorEntryPos = null;
        doorState = DoorHandlingState.NONE;
        doorStateTicks = 0;
        doorConfirmTicks = 0;
        if (client != null && client.options != null) {
            client.options.keySprint.setDown(false);
        }
    }

    public void tickCooldowns() {
        if (pathRecalcCooldown > 0) pathRecalcCooldown--;
        if (doorInteractCooldown > 0) doorInteractCooldown--;
        if (jumpCooldown > 0) jumpCooldown--;
        if (airEscapeRecalcCooldown > 0) airEscapeRecalcCooldown--;
        if (elevatorScanCooldown > 0) elevatorScanCooldown--;
    }

    public void reset(Minecraft client) {
        currentPath.clear();
        lastGoalPos = null;
        pathRecalcCooldown = 0;
        doorInteractCooldown = 0;
        jumpCooldown = 0;
        lastStepBlockedUnreachable = false;
        lastClosedDoorPos = null;
        resetDoorState(client);
        stuckWindowAnchorPos = null;
        stuckWindowTicks = 0;
        stuckStages = 0;
        strafeTicks = 0;
        recoveringAir = false;
        airEscapePath.clear();
        airEscapeRecalcCooldown = 0;
        airRiseStuckTicks = 0;
        lastAirRecoveryY = Double.NaN;
        clearLongRangeWaypoint();
        clearElevatorState();
        BotEquipmentHelper.releaseMovementKeys(client);
    }

    public void clearPathOnly() {
        currentPath.clear();
        lastGoalPos = null;
        pathRecalcCooldown = 0;
        lastStepBlockedUnreachable = false;
        clearLongRangeWaypoint();
        clearElevatorState();
        resetDoorState(null);
    }

    private void clearElevatorState() {
        activeElevatorColumn = null;
        activeElevatorTopY = 0;
    }

    private void clearLongRangeWaypoint() {
        longRangeWaypoint = null;
        longRangeDestAnchor = null;
        longRangeWaypointTicks = 0;
        longRangeFlankIndex = 0;
    }

    public NavResult navigateTo(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            Vec3 destination,
            boolean allowSprint,
            double stopDist,
            boolean isEating,
            float maxTurnSpeed,
            boolean rotateLook,
            int maxNodes) {
        return navigateTo(
            client,
            player,
            level,
            gameMode,
            destination,
            allowSprint,
            stopDist,
            isEating,
            maxTurnSpeed,
            rotateLook,
            maxNodes,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW,
            false,
            false,
            null
        );
    }

    public NavResult navigateTo(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            Vec3 destination,
            boolean allowSprint,
            double stopDist,
            boolean isEating,
            float maxTurnSpeed,
            boolean rotateLook,
            int maxNodes,
            FarmPathfinder.PathOptions pathOptions,
            boolean protectFarmSoil,
            boolean closeDoorsAfterCrossing,
            Vec3 companionPos) {
        if (client == null || player == null || level == null || destination == null) {
            return NavResult.BLOCKED_UNREACHABLE;
        }
        lastStepBlockedUnreachable = false;
        FarmPathfinder.PathOptions resolvedOptions = pathOptions != null ? pathOptions : FarmPathfinder.PathOptions.COMBAT_FOLLOW;

        // 0. حارس التنفس تحت الماء: إذا احتاج البوت للأكسجين يعطي الأولوية للسطح/الجيب الهوائي ثم يعاود
        if (handleUrgentWaterBreathing(client, player, level, gameMode)) {
            if (doorState != DoorHandlingState.NONE) {
                resetDoorState(client);
            }
            return NavResult.MOVING;
        }

        // 0.5 إدارة دورة إغلاق الباب بعد عبوره (تُلغى إذا انتهت الحاجة أو عند تعطل الإغلاق)
        if (!closeDoorsAfterCrossing) {
            if (doorState != DoorHandlingState.NONE) {
                resetDoorState(client);
            }
        } else if (handleDoorCycle(client, player, level, gameMode, companionPos)) {
            return NavResult.MOVING;
        }

        // 1. التحقق من الوصول ثلاثي الأبعاد للهدف
        double finalDx = destination.x - player.getX();
        double finalDz = destination.z - player.getZ();
        double finalDy = Math.abs(destination.y - player.getY());
        double horizDistSq = finalDx * finalDx + finalDz * finalDz;
        if (horizDistSq <= stopDist * stopDist && finalDy <= Math.max(1.8, stopDist + 0.5)) {
            BotEquipmentHelper.releaseMovementKeys(client);
            if (isEntityInWater(level, player)) {
                maintainWaterBuoyancy(client, player, level, null);
            }
            currentPath.clear();
            lastGoalPos = null;
            clearLongRangeWaypoint();
            stuckStages = 0;
            stuckWindowTicks = 0;
            stuckWindowAnchorPos = null;
            return NavResult.ARRIVED;
        }

        // 1.5 الصعود المباشر داخل مصعد الماء عندما يكون الهدف أعلى والـ Bot داخل عمود ماء صاعد بالفعل
        double verticalToDest = destination.y - player.getY();
        if (verticalToDest >= 1.8 && isInsideAscendingWaterElevator(level, player)) {
            clearElevatorState();
            clearLongRangeWaypoint();
            currentPath.clear();
            lastGoalPos = null;
            rideAscendingWaterElevator(client, player, level, destination, maxTurnSpeed, rotateLook);
            return NavResult.MOVING;
        }

        // 1.6 عند وجود فرق ارتفاع كبير للأعلى (>= 6 بلوكات): توجيه البوت إلى أقرب مصعد ماء صالح إن وجد
        Vec3 effectiveDestination = destination;
        boolean usingWaterElevatorApproach = false;
        if (verticalToDest >= 6.0) {
            if (activeElevatorColumn != null) {
                boolean stillValid = FarmPathfinder.isWater(level, activeElevatorColumn)
                    && !FarmPathfinder.isWaterColumnHazardous(level, activeElevatorColumn)
                    && player.getY() < activeElevatorTopY - 1.0;
                if (!stillValid) {
                    clearElevatorState();
                }
            }
            if (activeElevatorColumn == null && elevatorScanCooldown <= 0) {
                boolean pathReachesHigh = !currentPath.isEmpty()
                    && currentPath.get(currentPath.size() - 1).getY() >= destination.y - 4.0;
                if (!pathReachesHigh) {
                    WaterElevatorTarget found = findBestWaterElevator(level, player.blockPosition(), destination, 40);
                    if (found != null) {
                        activeElevatorColumn = found.entryWaterPos();
                        activeElevatorTopY = found.topY();
                        currentPath.clear();
                        lastGoalPos = null;
                        clearLongRangeWaypoint();
                    }
                    elevatorScanCooldown = 30;
                }
            }
            if (activeElevatorColumn != null) {
                effectiveDestination = Vec3.atBottomCenterOf(activeElevatorColumn);
                usingWaterElevatorApproach = true;
            }
        } else if (activeElevatorColumn != null) {
            clearElevatorState();
        }

        // تقسيم المسافات البعيدة (> 24 بلوكة) إلى مراحل وسطية، وتفعيل نقاط وسطية التفافية للمسافات المتوسطة (> 12 بلوكة) عند تعذر المسار المباشر
        double effDx = effectiveDestination.x - player.getX();
        double effDz = effectiveDestination.z - player.getZ();
        double effHorizDistSq = effDx * effDx + effDz * effDz;
        boolean longRangeMode = effHorizDistSq > 24.0 * 24.0;
        boolean mediumRangeFallbackActive = !longRangeMode && effHorizDistSq > 12.0 * 12.0 && longRangeWaypoint != null;
        boolean useStagedWaypoint = longRangeMode || mediumRangeFallbackActive;
        Vec3 navGoalDestination = effectiveDestination;
        int effectiveMaxNodes = maxNodes;
        if (useStagedWaypoint) {
            effectiveMaxNodes = Math.max(maxNodes, 6000);
            boolean reachedSubGoal = longRangeWaypoint == null
                || longRangeDestAnchor == null
                || longRangeDestAnchor.distanceToSqr(navGoalDestination) > 16.0 * 16.0
                || player.position().distanceToSqr(longRangeWaypoint) <= 6.5 * 6.5
                || longRangeWaypointTicks > (longRangeMode ? 180 : 120);
            if (reachedSubGoal) {
                if (longRangeMode) {
                    longRangeDestAnchor = navGoalDestination;
                    longRangeWaypoint = pickLongRangeIntermediateWaypoint(level, player, navGoalDestination, longRangeFlankIndex);
                    longRangeWaypointTicks = 0;
                    currentPath.clear();
                    lastGoalPos = null;
                } else {
                    clearLongRangeWaypoint();
                    useStagedWaypoint = false;
                    currentPath.clear();
                    lastGoalPos = null;
                }
            }
            if (useStagedWaypoint && longRangeWaypoint != null) {
                longRangeWaypointTicks++;
                effectiveDestination = longRangeWaypoint;
            }
        } else if (longRangeWaypoint != null) {
            clearLongRangeWaypoint();
        }
        if (usingWaterElevatorApproach) {
            effectiveMaxNodes = Math.max(effectiveMaxNodes, 8000);
        }

        BlockPos goalPos = BlockPos.containing(effectiveDestination.x, effectiveDestination.y, effectiveDestination.z);

        // 2. كاشف التعثر بنافذة زمنية (كل 10 تكات)
        updateStuckDetector(client, player, level, gameMode, effectiveDestination, protectFarmSoil, closeDoorsAfterCrossing);

        // 3. التحقق من صلاحية المسار الحالي وإعادة الحساب عند الحاجة
        boolean pathInvalid = isCurrentPathBlocked(level);
        boolean goalChanged = lastGoalPos == null
            || goalPos.distSqr(lastGoalPos) > 2.25
            || Math.abs(goalPos.getY() - lastGoalPos.getY()) >= 1;
        boolean needNewPath = currentPath.isEmpty() || pathInvalid || (pathRecalcCooldown <= 0 && goalChanged);

        if (needNewPath && pathRecalcCooldown <= 0) {
            lastGoalPos = goalPos;
            pathRecalcCooldown = useStagedWaypoint ? 12 : 8;
            FarmPathfinder.PathResult res = FarmPathfinder.findPathDetailed(
                level,
                player.blockPosition(),
                goalPos,
                effectiveMaxNodes,
                resolvedOptions
            );
            currentPath.clear();
            if (!res.path().isEmpty()) {
                currentPath.addAll(res.path());
                // إزالة العقدة الأولى إن كان البوت واقفاً فوق مركزها بالفعل ومعه عقدة تالية
                while (currentPath.size() > 1) {
                    BlockPos n0 = currentPath.get(0);
                    double d0x = player.getX() - (n0.getX() + 0.5);
                    double d0z = player.getZ() - (n0.getZ() + 0.5);
                    if (d0x * d0x + d0z * d0z < 0.25 && Math.abs(player.getY() - n0.getY()) < 0.75) {
                        currentPath.remove(0);
                    } else {
                        break;
                    }
                }
            } else {
                if (useStagedWaypoint || effHorizDistSq > 12.0 * 12.0) {
                    longRangeDestAnchor = navGoalDestination;
                    longRangeFlankIndex = (longRangeFlankIndex + 1) % 9;
                    longRangeWaypoint = pickLongRangeIntermediateWaypoint(level, player, navGoalDestination, longRangeFlankIndex);
                    longRangeWaypointTicks = 0;
                    lastGoalPos = null;
                }
                pathRecalcCooldown = 12;
            }
        }

        // 4. تحديد الهدف اللحظي التالي دون السقوط في خط مستقيم أعمى عند انسداد الطريق
        boolean inWater = isEntityInWater(level, player);
        Vec3 nextTarget;
        if (!currentPath.isEmpty()) {
            // تنعيم آمن: تخطي العقدة 0 فقط إذا كانت العقدة 1 قريبة وآمنة ومكشوفة بدون حفر أو حوائط أو قص فوق الماء
            if (currentPath.size() >= 2) {
                BlockPos node1 = currentPath.get(1);
                double d1x = player.getX() - (node1.getX() + 0.5);
                double d1z = player.getZ() - (node1.getZ() + 0.5);
                boolean dryShortcut = !inWater && !FarmPathfinder.isWater(level, node1) && !FarmPathfinder.isWater(level, node1.below());
                if (d1x * d1x + d1z * d1z < 1.15
                    && Math.abs(player.getY() - node1.getY()) < 0.6
                    && isDirectGroundStepSafe(level, player.position(), Vec3.atBottomCenterOf(node1), 2.5)
                    && (!dryShortcut || !hasWaterAlongSegment(level, player.position(), Vec3.atBottomCenterOf(node1)))) {
                    currentPath.remove(0);
                }
            }

            BlockPos nextNode = currentPath.get(0);
            double nx = nextNode.getX() + 0.5;
            double ny = nextNode.getY();
            double nz = nextNode.getZ() + 0.5;

            double ndx = player.getX() - nx;
            double ndz = player.getZ() - nz;
            double reachThresholdSq = (currentPath.size() == 1) ? 0.49 : (allowSprint ? 0.56 : 0.42);
            double yReachLimit = inWater ? 0.75 : 1.2;
            if (ndx * ndx + ndz * ndz < reachThresholdSq && Math.abs(player.getY() - ny) < yReachLimit) {
                currentPath.remove(0);
                if (!currentPath.isEmpty()) {
                    nextNode = currentPath.get(0);
                    nextTarget = new Vec3(nextNode.getX() + 0.5, nextNode.getY(), nextNode.getZ() + 0.5);
                } else if (longRangeMode) {
                    longRangeDestAnchor = navGoalDestination;
                    longRangeWaypoint = pickLongRangeIntermediateWaypoint(level, player, navGoalDestination, longRangeFlankIndex);
                    longRangeWaypointTicks = 0;
                    lastGoalPos = null;
                    return NavResult.MOVING;
                } else if (useStagedWaypoint) {
                    clearLongRangeWaypoint();
                    lastGoalPos = null;
                    return NavResult.MOVING;
                } else if (isDirectGroundStepSafe(level, player.position(), effectiveDestination, Math.max(stopDist + 3.0, 5.0))) {
                    nextTarget = effectiveDestination;
                } else {
                    BotEquipmentHelper.releaseMovementKeys(client);
                    maintainWaterBuoyancy(client, player, level, null);
                    lastStepBlockedUnreachable = true;
                    return NavResult.BLOCKED_UNREACHABLE;
                }
            } else {
                nextTarget = new Vec3(nx, ny, nz);
            }
        } else {
            // إذا لم يجد A* أي مسار، لا نتجه بخط مستقيم إلا إذا كان الخط المباشر قصيراً وآمناً بالكامل
            if (isDirectGroundStepSafe(level, player.position(), effectiveDestination, 6.0)) {
                nextTarget = effectiveDestination;
            } else if (longRangeMode || effHorizDistSq > 12.0 * 12.0) {
                longRangeDestAnchor = navGoalDestination;
                longRangeFlankIndex = (longRangeFlankIndex + 1) % 9;
                longRangeWaypoint = pickLongRangeIntermediateWaypoint(level, player, navGoalDestination, longRangeFlankIndex);
                longRangeWaypointTicks = 0;
                lastGoalPos = null;
                BotEquipmentHelper.releaseMovementKeys(client);
                maintainWaterBuoyancy(client, player, level, null);
                return NavResult.MOVING;
            } else {
                BotEquipmentHelper.releaseMovementKeys(client);
                maintainWaterBuoyancy(client, player, level, null);
                lastStepBlockedUnreachable = true;
                return NavResult.BLOCKED_UNREACHABLE;
            }
        }

        // 5. فتح الأبواب وبوابات السياج استباقياً قبل التصادم وتتبع العبور عند تفعيل الإغلاق التلقائي
        openDoorsAhead(player, level, gameMode, nextTarget.x, nextTarget.z, closeDoorsAfterCrossing);

        // 6. تنفيذ الحركة الآمنة مع فحص المخاطر والسقوط والسباحة والغوص وحماية التربة الزراعية
        executeMove(client, player, level, nextTarget.x, nextTarget.y, nextTarget.z, allowSprint, isEating, maxTurnSpeed, rotateLook, protectFarmSoil);
        return NavResult.MOVING;
    }

    private record WaterElevatorTarget(BlockPos entryWaterPos, int topY, boolean isBubbleColumn) {}

    private static boolean isInsideAscendingWaterElevator(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return false;
        BlockPos feet = player.blockPosition();
        if (FarmPathfinder.isWaterColumnHazardous(level, feet)) {
            return false;
        }
        if (FarmPathfinder.isUpwardBubbleColumn(level, feet) || FarmPathfinder.isUpwardBubbleColumn(level, feet.above())) {
            return true;
        }
        return FarmPathfinder.isWater(level, feet)
            && FarmPathfinder.isWater(level, feet.above())
            && FarmPathfinder.isPassable(level, feet.above(2));
    }

    private static void rideAscendingWaterElevator(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            Vec3 destination,
            float maxTurnSpeed,
            boolean rotateLook) {
        client.options.keyShift.setDown(false);
        client.options.keySprint.setDown(false);
        player.setSprinting(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);
        client.options.keyDown.setDown(false);

        BlockPos col = player.blockPosition();
        double cx = col.getX() + 0.5;
        double cz = col.getZ() + 0.5;
        double dx = cx - player.getX();
        double dz = cz - player.getZ();
        double offSq = dx * dx + dz * dz;

        if (offSq > 0.05) {
            if (rotateLook) {
                BotEquipmentHelper.smoothLookAt(player, cx, player.getEyeY() + 0.6, cz, maxTurnSpeed);
            }
            client.options.keyUp.setDown(true);
        } else {
            client.options.keyUp.setDown(false);
            if (rotateLook && destination != null) {
                BotEquipmentHelper.smoothLookAt(player, destination.x, player.getEyeY() + 0.8, destination.z, maxTurnSpeed);
            }
        }
        client.options.keyJump.setDown(true);
    }

    private static WaterElevatorTarget findBestWaterElevator(ClientLevel level, BlockPos playerPos, Vec3 destination, int radius) {
        if (level == null || playerPos == null || destination == null) return null;

        WaterElevatorTarget best = null;
        double bestScore = Double.MAX_VALUE;
        int minY = level.getMinY();
        int maxScanTopY = Math.min(level.getMaxY() - 2, Math.max((int) Math.ceil(destination.y) + 6, playerPos.getY() + 160));
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        for (int rx = -radius; rx <= radius; rx++) {
            for (int rz = -radius; rz <= radius; rz++) {
                int x = playerPos.getX() + rx;
                int z = playerPos.getZ() + rz;

                // فحص سريع للعمود حول مستوى اللاعب لاكتشاف أي عمود ماء/فقاعات دون إهدار الأداء
                BlockPos seedWater = null;
                for (int dy = -4; dy <= 6; dy += 2) {
                    BlockPos probe = new BlockPos(x, playerPos.getY() + dy, z);
                    if (FarmPathfinder.isWater(level, probe) && !FarmPathfinder.isWaterColumnHazardous(level, probe)) {
                        seedWater = probe;
                        break;
                    }
                }
                if (seedWater == null) continue;

                // تتبع العمود للأسفل للتأكد من عدم وجود ماغما ساحبة وإيجاد القاعدة
                int baseY = seedWater.getY();
                boolean hazardous = false;
                while (baseY > minY + 1) {
                    BlockPos below = new BlockPos(x, baseY - 1, z);
                    BlockState belowState = level.getBlockState(below);
                    if (belowState.is(Blocks.MAGMA_BLOCK) || FarmPathfinder.isHazard(belowState)) {
                        hazardous = true;
                        break;
                    }
                    if (!FarmPathfinder.isWater(level, below)) {
                        break;
                    }
                    baseY--;
                    if (seedWater.getY() - baseY > 24) break;
                }
                if (hazardous) continue;

                // تتبع العمود للأعلى لإيجاد قمة المصعد المائي
                int topY = seedWater.getY();
                boolean hasBubble = FarmPathfinder.isUpwardBubbleColumn(level, seedWater);
                while (topY < maxScanTopY) {
                    BlockPos above = new BlockPos(x, topY + 1, z);
                    if (!FarmPathfinder.isWater(level, above)) {
                        break;
                    }
                    if (!hasBubble && FarmPathfinder.isUpwardBubbleColumn(level, above)) {
                        hasBubble = true;
                    }
                    topY++;
                }

                // يجب أن يصعد العمود فعلاً لمسافة مفيدة (>= 4 بلوكات) وفوق ارتفاع اللاعب
                if (topY - baseY < 4 || topY < playerPos.getY() + 4) {
                    continue;
                }

                // البحث عن مدخل صالح للعمود قريب من مستوى اللاعب
                BlockPos entryPos = null;
                int minEntryY = Math.max(baseY, playerPos.getY() - 5);
                int maxEntryY = Math.min(topY - 2, playerPos.getY() + 6);
                for (int ey = minEntryY; ey <= maxEntryY; ey++) {
                    BlockPos cand = new BlockPos(x, ey, z);
                    if (!FarmPathfinder.isFeetPassable(level, cand) || !FarmPathfinder.isPassable(level, cand.above())) {
                        continue;
                    }
                    for (int[] d : dirs) {
                        BlockPos side = cand.offset(d[0], 0, d[1]);
                        if (FarmPathfinder.isFeetPassable(level, side)
                            && FarmPathfinder.isPassable(level, side.above())
                            && (hasSafeFloorAt(level, side.below()) || FarmPathfinder.isWater(level, side) || FarmPathfinder.isWater(level, side.below()))) {
                            entryPos = cand;
                            break;
                        }
                    }
                    if (entryPos != null) break;
                }
                if (entryPos == null) continue;

                // التحقق من وجود مخرج صالح قرب قمة المصعد
                boolean hasExit = false;
                for (int exitY = topY; exitY <= topY + 1 && !hasExit; exitY++) {
                    BlockPos topNode = new BlockPos(x, exitY, z);
                    for (int[] d : dirs) {
                        BlockPos side = topNode.offset(d[0], 0, d[1]);
                        if (FarmPathfinder.isFeetPassable(level, side)
                            && FarmPathfinder.isPassable(level, side.above())
                            && (hasSafeFloorAt(level, side.below()) || FarmPathfinder.isWater(level, side))) {
                            hasExit = true;
                            break;
                        }
                    }
                }
                if (!hasExit) continue;

                double distToEntry = Math.sqrt(rx * rx + rz * rz);
                double heightGapAtTop = Math.abs(destination.y - topY);
                double topHorizToDest = Math.hypot(destination.x - (x + 0.5), destination.z - (z + 0.5));
                double score = distToEntry * 1.2 + heightGapAtTop * 1.8 + topHorizToDest * 0.35 - (hasBubble ? 30.0 : 0.0);
                if (score < bestScore) {
                    bestScore = score;
                    best = new WaterElevatorTarget(entryPos.immutable(), topY, hasBubble);
                }
            }
        }
        return best;
    }

    private static boolean hasWaterAlongSegment(ClientLevel level, Vec3 from, Vec3 to) {
        if (level == null || from == null || to == null) return false;
        double dx = to.x - from.x;
        double dz = to.z - from.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        int steps = Math.max(2, (int) Math.ceil(horizDist / 0.35));
        int y = (int) Math.floor(from.y + 0.1);
        for (int i = 1; i <= steps; i++) {
            double f = (double) i / steps;
            BlockPos pos = BlockPos.containing(from.x + dx * f, y, from.z + dz * f);
            if (FarmPathfinder.isWater(level, pos) || FarmPathfinder.isWater(level, pos.below())) {
                return true;
            }
        }
        return false;
    }

    private Vec3 pickLongRangeIntermediateWaypoint(ClientLevel level, LocalPlayer player, Vec3 destination, int startFlankIndex) {
        double dx = destination.x - player.getX();
        double dz = destination.z - player.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist <= 1.0) {
            return destination;
        }
        double baseAngle = Math.atan2(dz, dx);
        double[] angleOffsetsDeg = {0.0, 25.0, -25.0, 50.0, -50.0, 80.0, -80.0, 110.0, -110.0};
        double[] stepRadii = {
            Math.max(10.0, Math.min(28.0, horizDist * 0.55)),
            Math.max(7.0, Math.min(16.0, horizDist * 0.35))
        };
        int refY = player.blockPosition().getY();

        for (double stepRadius : stepRadii) {
            for (int k = 0; k < angleOffsetsDeg.length; k++) {
                double rad = baseAngle + Math.toRadians(angleOffsetsDeg[(startFlankIndex + k) % angleOffsetsDeg.length]);
                int wx = (int) Math.round(player.getX() + Math.cos(rad) * stepRadius);
                int wz = (int) Math.round(player.getZ() + Math.sin(rad) * stepRadius);
                BlockPos surface = findWalkableSurfaceColumn(level, wx, refY, wz);
                if (surface != null) {
                    return new Vec3(surface.getX() + 0.5, surface.getY(), surface.getZ() + 0.5);
                }
            }
        }
        double clampStep = Math.min(24.0, horizDist * 0.5);
        return new Vec3(player.getX() + (dx / horizDist) * clampStep, player.getY(), player.getZ() + (dz / horizDist) * clampStep);
    }

    private BlockPos findWalkableSurfaceColumn(ClientLevel level, int x, int refY, int z) {
        for (int dy = 14; dy >= -14; dy--) {
            BlockPos feet = new BlockPos(x, refY + dy, z);
            BlockState below = level.getBlockState(feet.below());
            if (!FarmPathfinder.isHazard(below)
                    && !FarmPathfinder.isHazard(level.getBlockState(feet))
                    && !below.isAir()
                    && !FarmPathfinder.isFenceOrWall(below)
                    && !FarmPathfinder.isChestOrContainer(below)
                    && !below.getCollisionShape(level, feet.below()).isEmpty()
                    && FarmPathfinder.isFeetPassable(level, feet)
                    && FarmPathfinder.isPassable(level, feet.above())) {
                return feet;
            }
        }
        for (int dy = 8; dy >= -8; dy--) {
            BlockPos feet = new BlockPos(x, refY + dy, z);
            if (FarmPathfinder.isWater(level, feet.below())
                    && !FarmPathfinder.isWaterColumnHazardous(level, feet)
                    && FarmPathfinder.isPassable(level, feet)
                    && FarmPathfinder.isPassable(level, feet.above())) {
                return feet;
            }
        }
        return null;
    }

    private void updateStuckDetector(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            Vec3 destination,
            boolean protectFarmSoil,
            boolean trackDoorForClosing) {
        if (stuckWindowAnchorPos == null) {
            stuckWindowAnchorPos = player.position();
            stuckWindowTicks = 0;
            return;
        }

        stuckWindowTicks++;
        if (stuckWindowTicks >= 10) {
            double movedSq = player.position().distanceToSqr(stuckWindowAnchorPos);
            stuckWindowAnchorPos = player.position();
            stuckWindowTicks = 0;
            if (movedSq < 0.12) {
                stuckStages++;
            } else {
                stuckStages = 0;
                strafeTicks = 0;
            }
        }

        if (stuckStages >= 1) {
            openDoorsAhead(player, level, gameMode, destination.x, destination.z, trackDoorForClosing);

            boolean soilProtected = protectFarmSoil
                && (isStandingOnFarmSoil(player, level) || isStandingOnChest(player, level));
            boolean hasObs = isObstacleDirectlyAhead(player, level, destination.x, destination.z)
                || hasStepDirectlyAhead(player, level, destination.x, destination.z);
            if (!soilProtected && player.onGround() && hasObs && isCeilingClear(level, player.blockPosition()) && jumpCooldown <= 0) {
                client.options.keyJump.setDown(true);
                jumpCooldown = 12;
            }

            // مناورة جانبية آمنة فقط إذا لم تكن الجهة الجانبية خطرة أو هاوية
            strafeTicks++;
            double lookRad = Math.toRadians(player.getYRot());
            double rightX = -Math.cos(lookRad);
            double rightZ = -Math.sin(lookRad);
            double checkSideX = strafeRight ? rightX : -rightX;
            double checkSideZ = strafeRight ? rightZ : -rightZ;
            if (!isHazardOrDropAhead(level, player, checkSideX, checkSideZ)) {
                client.options.keyRight.setDown(strafeRight);
                client.options.keyLeft.setDown(!strafeRight);
            } else {
                client.options.keyRight.setDown(false);
                client.options.keyLeft.setDown(false);
                strafeRight = !strafeRight;
            }

            if (strafeTicks > 8) {
                strafeRight = !strafeRight;
                strafeTicks = 0;
            }

            if (stuckStages >= 2) {
                currentPath.clear();
                lastGoalPos = null;
                pathRecalcCooldown = 0;
                stuckStages = 0;
                client.options.keyJump.setDown(false);
            }
        } else {
            client.options.keyLeft.setDown(false);
            client.options.keyRight.setDown(false);
        }
    }

    private boolean isCurrentPathBlocked(ClientLevel level) {
        if (currentPath.isEmpty()) return false;
        int limit = Math.min(2, currentPath.size());
        for (int i = 0; i < limit; i++) {
            BlockPos node = currentPath.get(i);
            if (!FarmPathfinder.isFeetPassable(level, node)
                || !FarmPathfinder.isPassable(level, node.above())
                || FarmPathfinder.isHazard(level.getBlockState(node))
                || FarmPathfinder.isHazard(level.getBlockState(node.below()))
                || FarmPathfinder.isWaterColumnHazardous(level, node)) {
                return true;
            }
        }
        return false;
    }

    private void executeMove(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            double tx,
            double ty,
            double tz,
            boolean sprint,
            boolean isEating,
            float maxTurnSpeed,
            boolean rotateLook,
            boolean protectFarmSoil) {
        boolean inWater = isEntityInWater(level, player);
        boolean eyesInWater = isEyesInWater(level, player);

        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        double distSq = dx * dx + dz * dz;
        double dyToTarget = ty - player.getY();

        if (inWater) {
            // لا نستخدم الانحناء (Shift) أو الركض الغاطس (Sprint) داخل الماء حتى لا يعلق البوت منحنياً أو يغطس ويغرق
            client.options.keyShift.setDown(false);
            client.options.keySprint.setDown(false);
            player.setSprinting(false);

            if (rotateLook && distSq > 0.01) {
                // إبقاء النظر أفقياً أو مرفوعاً قليلاً في الماء لتسهيل الطفو والخروج إلى الضفة
                double lookAimY = (dyToTarget > 0.4) ? (ty + 1.1) : Math.max(player.getEyeY(), ty + 0.85);
                BotEquipmentHelper.smoothLookAt(player, tx, lookAimY, tz, maxTurnSpeed);
            }

            if (distSq >= 0.04) {
                double moveLen = Math.sqrt(distSq);
                double normX = dx / moveLen;
                double normZ = dz / moveLen;
                BlockPos aheadPos = BlockPos.containing(player.getX() + normX * 0.85, player.getY() + 0.1, player.getZ() + normZ * 0.85);
                if (FarmPathfinder.isHazard(level.getBlockState(aheadPos))
                    || FarmPathfinder.isHazard(level.getBlockState(aheadPos.below()))
                    || FarmPathfinder.isWaterColumnHazardous(level, aheadPos)) {
                    client.options.keyUp.setDown(false);
                    client.options.keyJump.setDown(eyesInWater || !player.onGround());
                    currentPath.clear();
                    lastGoalPos = null;
                    pathRecalcCooldown = 0;
                    return;
                }
                client.options.keyUp.setDown(true);
            } else {
                client.options.keyUp.setDown(false);
            }

            // الأصل دائماً هو الطفو فوق سطح الماء؛ لا يُسمح بالهبوط إلا لهدف غارق بعمق وبأكسجين مرتفع جداً (> 75%)
            boolean intentionalDeepDive = dyToTarget < -1.8
                && getAirRatio(player) > 0.75
                && hasOpenWaterSurfaceAbove(level, player.blockPosition());
            if (intentionalDeepDive) {
                client.options.keyJump.setDown(false);
            } else {
                boolean headSubmerged = eyesInWater || player.isUnderWater() || FarmPathfinder.isWater(level, player.blockPosition().above());
                boolean stepOutUp = dyToTarget > 0.25
                    || isObstacleDirectlyAhead(player, level, tx, tz)
                    || hasStepDirectlyAhead(player, level, tx, tz);
                client.options.keyJump.setDown(headSubmerged || !player.onGround() || stepOutUp);
            }
            return;
        }

        client.options.keyShift.setDown(false);

        if (distSq < 0.04) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            player.setSprinting(false);
            return;
        }

        if (rotateLook) {
            BotEquipmentHelper.smoothLookAt(player, tx, player.getEyeY(), tz, maxTurnSpeed);
        }

        double moveLen = Math.sqrt(distSq);
        double normX = dx / moveLen;
        double normZ = dz / moveLen;

        // فحص المخاطر والسقوط قبل التقدم مباشرة (مع السماح بعبور الجسور الضيقة الموثّقة بـ A* دون توقف كاذب)
        boolean followingPath = !currentPath.isEmpty();
        if (isHazardOrDropAhead(level, player, normX, normZ, followingPath)) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            player.setSprinting(false);
            currentPath.clear();
            lastGoalPos = null;
            pathRecalcCooldown = 0;
            return;
        }

        client.options.keyUp.setDown(true);
        // إيقاف الركض فوق الجسور الضيقة أو الحواف المائية للمشي بثبات دقيق دون انزلاق في الماء
        boolean onNarrowOrWaterEdge = isOnNarrowBridgeOrWaterEdge(level, player.blockPosition());
        boolean canSprint = sprint && !onNarrowOrWaterEdge && !isEating && player.getFoodData().getFoodLevel() > 6;
        client.options.keySprint.setDown(canSprint);
        player.setSprinting(canSprint);

        boolean soilProtected = protectFarmSoil
            && (isStandingOnFarmSoil(player, level) || isStandingOnChest(player, level));
        boolean isNodeUp = !currentPath.isEmpty() && (ty - player.getY() >= 0.62);
        boolean ceilingOk = isCeilingClear(level, player.blockPosition());
        boolean obstacleAhead = isObstacleDirectlyAhead(player, level, tx, tz) || hasStepDirectlyAhead(player, level, tx, tz);
        boolean needsJump = !soilProtected && (isNodeUp || obstacleAhead) && player.onGround() && ceilingOk && jumpCooldown <= 0;

        if (needsJump) {
            client.options.keyJump.setDown(true);
            jumpCooldown = 10;
        } else if (stuckStages == 0) {
            client.options.keyJump.setDown(false);
        }
    }

    /**
     * التحقق من وقوف البوت فوق تربة زراعية أو رمال أرواح أو محصول لمنع إفسادها بالقفز.
     */
    public static boolean isStandingOnFarmSoil(LocalPlayer player, ClientLevel level) {
        if (player == null || level == null) return false;
        BlockPos feet = player.blockPosition();
        BlockState atFeet = level.getBlockState(feet);
        BlockState belowFeet = level.getBlockState(feet.below());
        return atFeet.is(Blocks.FARMLAND) || atFeet.is(Blocks.SOUL_SAND)
            || belowFeet.is(Blocks.FARMLAND) || belowFeet.is(Blocks.SOUL_SAND)
            || atFeet.getBlock() instanceof CropBlock
            || belowFeet.getBlock() instanceof CropBlock
            || atFeet.getBlock() instanceof NetherWartBlock
            || belowFeet.getBlock() instanceof NetherWartBlock;
    }

    public static boolean isStandingOnChest(LocalPlayer player, ClientLevel level) {
        if (player == null || level == null) return false;
        BlockPos feet = player.blockPosition();
        return FarmPathfinder.isChestOrContainer(level.getBlockState(feet))
            || FarmPathfinder.isChestOrContainer(level.getBlockState(feet.below()));
    }

    public void openDoorsAhead(LocalPlayer player, ClientLevel level, MultiPlayerGameMode gameMode, double tx, double tz) {
        openDoorsAhead(player, level, gameMode, tx, tz, false);
    }

    /**
     * فتح الأبواب وبوابات السياج المغلقة استباقياً في العقد القادمة أو أمام البوت مباشرة، مع خيار تتبع العبور لإغلاقها بعد المرور.
     */
    public void openDoorsAhead(
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            double tx,
            double tz,
            boolean trackDoorForClosing) {
        if (player == null || level == null || gameMode == null || doorInteractCooldown > 0) return;

        clearLastClosedDoorIfFar(player);

        // 1. فحص العقدتين القادمتين في مسار A*
        int checkNodes = Math.min(2, currentPath.size());
        for (int i = 0; i < checkNodes; i++) {
            BlockPos node = currentPath.get(i);
            for (int oy = 0; oy <= 1; oy++) {
                BlockPos cand = node.above(oy);
                if (tryInteractDoor(player, level, gameMode, cand, 2.6, trackDoorForClosing)) {
                    return;
                }
            }
        }

        // 2. فحص مباشر أمام اتجاه الحركة (0.85 إلى 1.85 بلوكة)
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len > 0.1) {
            double normX = dx / len;
            double normZ = dz / len;
            for (double d = 0.85; d <= 1.85; d += 0.5) {
                BlockPos pFeet = BlockPos.containing(player.getX() + normX * d, player.getY() + 0.2, player.getZ() + normZ * d);
                if (tryInteractDoor(player, level, gameMode, pFeet, 2.6, trackDoorForClosing)
                    || tryInteractDoor(player, level, gameMode, pFeet.above(), 2.6, trackDoorForClosing)) {
                    return;
                }
            }
        }

        // 3. عند تفعيل الإغلاق التلقائي، تتبع الأبواب المفتوحة مسبقاً التي يعبرها البوت لإغلاقها خلفه
        if (trackDoorForClosing && doorState == DoorHandlingState.NONE) {
            BlockPos feet = player.blockPosition();
            Vec3 look = player.getViewVector(1.0F);
            double lookHorizLen = Math.sqrt(look.x * look.x + look.z * look.z);
            for (int ox = -1; ox <= 1; ox++) {
                for (int oz = -1; oz <= 1; oz++) {
                    for (int oy = 0; oy <= 1; oy++) {
                        BlockPos checkPos = feet.offset(ox, oy, oz);
                        if (lastClosedDoorPos != null && checkPos.equals(lastClosedDoorPos)) {
                            continue;
                        }
                        BlockState state = level.getBlockState(checkPos);
                        boolean isOpenDoor = FarmPathfinder.isOpenableDoor(state) && state.getValue(DoorBlock.OPEN);
                        boolean isOpenGate = FarmPathfinder.isOpenableGate(state) && state.getValue(FenceGateBlock.OPEN);
                        if (!isOpenDoor && !isOpenGate) {
                            continue;
                        }
                        double toDoorX = (checkPos.getX() + 0.5) - player.getX();
                        double toDoorZ = (checkPos.getZ() + 0.5) - player.getZ();
                        double hDist = Math.sqrt(toDoorX * toDoorX + toDoorZ * toDoorZ);
                        if (hDist > 0.1 && lookHorizLen > 0.01) {
                            double dot = (look.x * toDoorX + look.z * toDoorZ) / (lookHorizLen * hDist);
                            if (dot < 0.2) {
                                continue;
                            }
                        }
                        if (player.distanceToSqr(checkPos.getX() + 0.5, checkPos.getY() + 0.5, checkPos.getZ() + 0.5) <= 1.25 * 1.25) {
                            activeDoorPos = checkPos.immutable();
                            activeDoorEntryPos = player.position();
                            doorState = DoorHandlingState.STEPPING_THROUGH;
                            doorStateTicks = 0;
                            return;
                        }
                    }
                }
            }
        }
    }

    private void clearLastClosedDoorIfFar(LocalPlayer player) {
        if (lastClosedDoorPos == null || player == null) return;
        double distSq = player.distanceToSqr(
            lastClosedDoorPos.getX() + 0.5,
            lastClosedDoorPos.getY() + 0.5,
            lastClosedDoorPos.getZ() + 0.5
        );
        if (distSq > 4.5 * 4.5) {
            lastClosedDoorPos = null;
        }
    }

    private boolean isCompanionBlockingDoorClose(BlockPos doorPos, Vec3 entryPos, Vec3 companionPos) {
        if (companionPos == null || doorPos == null) return false;
        double doorX = doorPos.getX() + 0.5;
        double doorZ = doorPos.getZ() + 0.5;
        double cdx = companionPos.x - doorX;
        double cdz = companionPos.z - doorZ;
        double cDistSq = cdx * cdx + cdz * cdz;
        if (cDistSq <= 2.3 * 2.3) {
            return true;
        }
        if (entryPos != null && cDistSq <= 6.0 * 6.0) {
            double entryX = doorX - entryPos.x;
            double entryZ = doorZ - entryPos.z;
            if (entryX * cdx + entryZ * cdz <= 0.15) {
                return true;
            }
        }
        return false;
    }

    private boolean handleDoorCycle(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            Vec3 companionPos) {
        clearLastClosedDoorIfFar(player);
        if (doorState == DoorHandlingState.NONE || activeDoorPos == null) {
            return false;
        }

        doorStateTicks++;
        if (doorStateTicks > 80) {
            resetDoorState(client);
            return false;
        }

        BlockState state = level.getBlockState(activeDoorPos);
        boolean isOpen = (FarmPathfinder.isOpenableDoor(state) && state.getValue(DoorBlock.OPEN))
            || (FarmPathfinder.isOpenableGate(state) && state.getValue(FenceGateBlock.OPEN));

        if (!isOpen && doorState != DoorHandlingState.CONFIRMING) {
            resetDoorState(client);
            return false;
        }

        double doorCenterX = activeDoorPos.getX() + 0.5;
        double doorCenterY = activeDoorPos.getY() + 0.5;
        double doorCenterZ = activeDoorPos.getZ() + 0.5;
        double currX = player.getX() - doorCenterX;
        double currZ = player.getZ() - doorCenterZ;
        double hDist = Math.sqrt(currX * currX + currZ * currZ);

        if (doorState == DoorHandlingState.STEPPING_THROUGH) {
            if (activeDoorEntryPos == null) {
                activeDoorEntryPos = player.position();
            }
            if (hDist > 4.2) {
                resetDoorState(client);
                return false;
            }
            double entryX = doorCenterX - activeDoorEntryPos.x;
            double entryZ = doorCenterZ - activeDoorEntryPos.z;
            double crossDot = entryX * currX + entryZ * currZ;

            if (crossDot > 0.05 && hDist >= 1.35) {
                if (isCompanionBlockingDoorClose(activeDoorPos, activeDoorEntryPos, companionPos)) {
                    lastClosedDoorPos = activeDoorPos;
                    resetDoorState(client);
                    return false;
                }
                BotEquipmentHelper.releaseMovementKeys(client);
                doorState = DoorHandlingState.TURNING_AND_CLOSING;
                doorStateTicks = 0;
                return true;
            }
            return false;
        }

        if (doorState == DoorHandlingState.TURNING_AND_CLOSING) {
            if (player.isUsingItem() || gameMode == null
                    || isCompanionBlockingDoorClose(activeDoorPos, activeDoorEntryPos, companionPos)) {
                resetDoorState(client);
                return false;
            }

            BotEquipmentHelper.releaseMovementKeys(client);
            BotEquipmentHelper.smoothLookAt(player, doorCenterX, doorCenterY, doorCenterZ, 180.0f);

            if (isOpen) {
                int safeSlot = BotEquipmentHelper.findSafeInteractionSlot(player);
                if (safeSlot != -1 && safeSlot != player.getInventory().getSelectedSlot()) {
                    BotEquipmentHelper.selectHotbarSlot(player, safeSlot);
                }
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(activeDoorPos), Direction.UP, activeDoorPos, false);
                gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                player.swing(InteractionHand.MAIN_HAND);
            }

            doorState = DoorHandlingState.CONFIRMING;
            doorConfirmTicks = 3;
            return true;
        }

        if (doorState == DoorHandlingState.CONFIRMING) {
            BotEquipmentHelper.releaseMovementKeys(client);
            if (doorConfirmTicks > 0) {
                doorConfirmTicks--;
                return true;
            }
            doorInteractCooldown = 15;
            lastClosedDoorPos = activeDoorPos;
            resetDoorState(client);
            return false;
        }

        return false;
    }

    private boolean tryInteractDoor(
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            BlockPos pos,
            double maxDist,
            boolean trackDoorForClosing) {
        if (lastClosedDoorPos != null && pos.equals(lastClosedDoorPos)) {
            return false;
        }
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > maxDist * maxDist) {
            return false;
        }
        BlockState st = level.getBlockState(pos);
        boolean isDoor = FarmPathfinder.isOpenableDoor(st) && !st.getValue(DoorBlock.OPEN);
        boolean isGate = FarmPathfinder.isOpenableGate(st) && !st.getValue(FenceGateBlock.OPEN);
        if (isDoor || isGate) {
            if (!player.isUsingItem()) {
                int safeSlot = BotEquipmentHelper.findSafeInteractionSlot(player);
                if (safeSlot != -1 && safeSlot != player.getInventory().getSelectedSlot()) {
                    BotEquipmentHelper.selectHotbarSlot(player, safeSlot);
                }
            }
            BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
            gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            player.swing(InteractionHand.MAIN_HAND);
            doorInteractCooldown = 8;
            if (trackDoorForClosing && doorState == DoorHandlingState.NONE) {
                activeDoorPos = pos.immutable();
                activeDoorEntryPos = player.position();
                doorState = DoorHandlingState.STEPPING_THROUGH;
                doorStateTicks = 0;
            }
            return true;
        }
        return false;
    }

    /**
     * التحقق من سلامة السير في خط مستقيم قصير (لا سياج، لا جدار، لا مخاطر، ولا هاوية).
     */
    public static boolean isDirectGroundStepSafe(ClientLevel level, Vec3 from, Vec3 to, double maxDirectDist) {
        if (level == null || from == null || to == null) return false;
        double dx = to.x - from.x;
        double dz = to.z - from.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist > maxDirectDist || Math.abs(to.y - from.y) > 2.5) {
            return false;
        }
        if (horizDist < 0.25) return true;

        int steps = Math.max(2, (int) Math.ceil(horizDist / 0.45));
        int currentSimY = (int) Math.floor(from.y + 0.1);
        for (int i = 1; i <= steps; i++) {
            double f = (double) i / steps;
            double cx = from.x + dx * f;
            double cz = from.z + dz * f;

            BlockPos feet = BlockPos.containing(cx, currentSimY, cz);
            BlockState feetState = level.getBlockState(feet);
            BlockState headState = level.getBlockState(feet.above());
            BlockState belowState = level.getBlockState(feet.below());

            if (FarmPathfinder.isHazard(feetState) || FarmPathfinder.isHazard(headState) || FarmPathfinder.isHazard(belowState)
                || FarmPathfinder.isWaterColumnHazardous(level, feet)) {
                return false;
            }
            if (FarmPathfinder.isFenceOrWall(feetState) || FarmPathfinder.isFenceOrWall(headState) || FarmPathfinder.isFenceOrWall(belowState)) {
                return false;
            }

            if (!FarmPathfinder.isFeetPassable(level, feet) || !FarmPathfinder.isPassable(level, feet.above())) {
                // تجربة الصعود لدرجة واحدة إن كانت الكتلة الحاملة صلبة وآمنة والمساحة فوقها سالكة
                BlockPos stepUp = feet.above();
                var feetShape = feetState.getCollisionShape(level, feet);
                boolean solidStepFloor = !feetShape.isEmpty()
                    && feetShape.max(Direction.Axis.Y) >= 0.45
                    && !FarmPathfinder.isChestOrContainer(feetState);
                if (solidStepFloor
                    && FarmPathfinder.isFeetPassable(level, stepUp)
                    && FarmPathfinder.isPassable(level, stepUp.above())
                    && FarmPathfinder.isPassable(level, feet.above(2))) {
                    currentSimY++;
                    continue;
                }
                return false;
            }

            // فحص عدم وجود هاوية أعمق من 3 بلوكات أو لافا/ماغما خطرة
            if (!hasSafeLandingDepth(level, feet, 3)) {
                return false;
            }
            if (belowState.isAir() && hasSafeFloorAt(level, feet.below(2))) {
                currentSimY--;
            }
        }
        return true;
    }

    /**
     * التحقق من وقوف البوت فوق جسر ضيق أو بمحاذاة ماء لتخفيف السرعة (إيقاف Sprint) ومنع الانزلاق في الماء.
     */
    private static boolean isOnNarrowBridgeOrWaterEdge(ClientLevel level, BlockPos feet) {
        if (level == null || feet == null) return false;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int openOrWaterSides = 0;
        for (int[] d : dirs) {
            BlockPos adj = feet.offset(d[0], 0, d[1]);
            if (FarmPathfinder.isWater(level, adj) || FarmPathfinder.isWater(level, adj.below())) {
                return true;
            }
            if (!hasSafeFloorAt(level, adj.below()) && !hasSafeFloorAt(level, adj.below(2))) {
                openOrWaterSides++;
            }
        }
        return openOrWaterSides >= 2;
    }

    /**
     * فحص وجود خطر بيئي أو سقوط خطير أمام البوت بعرض جسم اللاعب (±0.32 بلوكة).
     */
    public static boolean isHazardOrDropAhead(ClientLevel level, LocalPlayer player, double dirX, double dirZ) {
        return isHazardOrDropAhead(level, player, dirX, dirZ, false);
    }

    /**
     * فحص المخاطر والسقوط أمام البوت: عند اتباع مسار A* موثّق (narrowPathCheck=true) يُفحص السقوط على المركز فقط
     * حتى يتمكن البوت من عبور الجسور الضيقة (عرض بلوكة واحدة) دون توقف متكرر.
     */
    public static boolean isHazardOrDropAhead(ClientLevel level, LocalPlayer player, double dirX, double dirZ, boolean narrowPathCheck) {
        if (level == null || player == null) return false;
        double len = Math.sqrt(dirX * dirX + dirZ * dirZ);
        if (len < 0.001) return false;
        double nx = dirX / len;
        double nz = dirZ / len;
        double sideX = -nz;
        double sideZ = nx;

        double lookDist = narrowPathCheck ? 0.60 : 0.85;
        double[] lateralOffsets = narrowPathCheck ? new double[]{-0.20, 0.0, 0.20} : new double[]{-0.32, 0.0, 0.32};
        for (double lat : lateralOffsets) {
            double cx = player.getX() + nx * lookDist + sideX * lat;
            double cz = player.getZ() + nz * lookDist + sideZ * lat;
            BlockPos feet = BlockPos.containing(cx, player.getY() + 0.1, cz);
            BlockPos below = feet.below();

            if (FarmPathfinder.isHazard(level.getBlockState(feet))
                || FarmPathfinder.isHazard(level.getBlockState(feet.above()))
                || FarmPathfinder.isHazard(level.getBlockState(below))
                || FarmPathfinder.isWaterColumnHazardous(level, feet)) {
                return true;
            }

            if ((!narrowPathCheck || lat == 0.0) && !hasSafeLandingDepth(level, feet, 3)) {
                return true;
            }
        }
        return false;
    }

    /**
     * التحقق من سلامة القفز للأمام (سقف خالٍ + هبوط آمن بدون مخاطر أو سقوط > 3 بلوكات) خصوصاً أثناء هروب الكريبر.
     */
    public static boolean isSafeToJumpAhead(ClientLevel level, LocalPlayer player, double dirX, double dirZ) {
        if (level == null || player == null) return false;
        if (!isCeilingClear(level, player.blockPosition())) return false;

        double len = Math.sqrt(dirX * dirX + dirZ * dirZ);
        if (len < 0.001) return false;
        double nx = dirX / len;
        double nz = dirZ / len;

        for (double dist : new double[]{1.2, 2.2}) {
            double cx = player.getX() + nx * dist;
            double cz = player.getZ() + nz * dist;
            BlockPos feet = BlockPos.containing(cx, player.getY() + 0.1, cz);
            if (FarmPathfinder.isHazard(level.getBlockState(feet))
                || FarmPathfinder.isHazard(level.getBlockState(feet.below()))
                || FarmPathfinder.isWaterColumnHazardous(level, feet)
                || !hasSafeLandingDepth(level, feet, 3)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasSafeLandingDepth(ClientLevel level, BlockPos feetPos, int maxDropDepth) {
        BlockState feetState = level.getBlockState(feetPos);
        if (FarmPathfinder.isHazard(feetState)) {
            return false;
        }
        if (FarmPathfinder.isWater(level, feetPos)) {
            return !FarmPathfinder.isWaterColumnHazardous(level, feetPos);
        }
        // إذا كانت البلوكة نفسها عند مستوى القدمين صلبة (مثل درجة صعود)، فهي تمثل أرضية صلبة
        if (!feetState.isAir() && !FarmPathfinder.isFeetPassable(level, feetPos)
            && !feetState.getCollisionShape(level, feetPos).isEmpty()) {
            return true;
        }
        for (int depth = 1; depth <= maxDropDepth + 1; depth++) {
            BlockPos check = feetPos.below(depth);
            BlockState st = level.getBlockState(check);
            if (FarmPathfinder.isHazard(st)) {
                return false;
            }
            if (depth <= maxDropDepth && FarmPathfinder.isWater(level, check)) {
                return !FarmPathfinder.isWaterColumnHazardous(level, check);
            }
            if (!st.isAir() && !st.getCollisionShape(level, check).isEmpty()) {
                return depth <= maxDropDepth + 1;
            }
        }
        return false;
    }

    private static boolean hasSafeFloorAt(ClientLevel level, BlockPos floorPos) {
        BlockState st = level.getBlockState(floorPos);
        return !st.isAir() && !FarmPathfinder.isHazard(st) && !st.getCollisionShape(level, floorPos).isEmpty();
    }

    public static boolean isCeilingClear(ClientLevel level, BlockPos pos) {
        return FarmPathfinder.isPassable(level, pos.above(2));
    }

    @SuppressWarnings("deprecation")
    public static boolean isObstacleDirectlyAhead(LocalPlayer player, ClientLevel level, double tx, double tz) {
        if (!player.horizontalCollision) return false;
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 0.05) return false;

        double dirX = dx / len;
        double dirZ = dz / len;

        BlockPos aheadPos = BlockPos.containing(player.getX() + dirX * 0.75, player.getY() + 0.2, player.getZ() + dirZ * 0.75);
        BlockState aheadState = level.getBlockState(aheadPos);
        if (aheadState.isAir()
            || !aheadState.blocksMotion()
            || FarmPathfinder.isFenceOrWall(aheadState)
            || FarmPathfinder.isOpenableDoor(aheadState)
            || FarmPathfinder.isOpenableGate(aheadState)) {
            return false;
        }
        var aheadShape = aheadState.getCollisionShape(level, aheadPos);
        if (aheadShape.isEmpty() || aheadShape.max(Direction.Axis.Y) <= 0.6) {
            return false;
        }

        BlockPos aboveAhead = aheadPos.above();
        BlockPos aboveAboveAhead = aheadPos.above(2);
        return FarmPathfinder.isFeetPassable(level, aboveAhead) && FarmPathfinder.isPassable(level, aboveAboveAhead);
    }

    @SuppressWarnings("deprecation")
    public static boolean hasStepDirectlyAhead(LocalPlayer player, ClientLevel level, double tx, double tz) {
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        double distXZ = Math.sqrt(dx * dx + dz * dz);
        if (distXZ < 0.1) return false;
        double normX = dx / distXZ;
        double normZ = dz / distXZ;

        BlockPos currentFoot = player.blockPosition();
        BlockPos aheadFoot = BlockPos.containing(player.getX() + normX * 0.75, player.getY() + 0.1, player.getZ() + normZ * 0.75);
        if (aheadFoot.equals(currentFoot)) {
            aheadFoot = BlockPos.containing(player.getX() + normX * 1.1, player.getY() + 0.1, player.getZ() + normZ * 1.1);
        }
        if (aheadFoot.equals(currentFoot)) return false;

        BlockState footState = level.getBlockState(aheadFoot);
        if (!footState.isAir()
            && footState.blocksMotion()
            && !FarmPathfinder.isFenceOrWall(footState)
            && !FarmPathfinder.isOpenableDoor(footState)
            && !FarmPathfinder.isOpenableGate(footState)) {
            var footShape = footState.getCollisionShape(level, aheadFoot);
            if (footShape.isEmpty() || footShape.max(Direction.Axis.Y) <= 0.6) {
                return false;
            }
            BlockPos aboveFoot = aheadFoot.above();
            BlockPos aboveAboveFoot = aheadFoot.above(2);
            return FarmPathfinder.isFeetPassable(level, aboveFoot) && FarmPathfinder.isPassable(level, aboveAboveFoot);
        }
        return false;
    }

    // =========================================================================
    // إدارة الغوص والعوم الآمن وحارس التنفس (منع الغرق دون تقييد الغوص)
    // =========================================================================

    public static boolean isEntityInWater(ClientLevel level, LocalPlayer player) {
        return player != null && (player.isInWater() || (level != null && FarmPathfinder.isWater(level, player.blockPosition())));
    }

    public static boolean isEyesInWater(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return false;
        if (player.isUnderWater()) {
            return true;
        }
        BlockPos eyePos = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        BlockPos slightlyBelowEye = BlockPos.containing(player.getX(), player.getEyeY() - 0.12, player.getZ());
        return FarmPathfinder.isWater(level, eyePos) || FarmPathfinder.isWater(level, slightlyBelowEye);
    }

    public static double getAirRatio(LocalPlayer player) {
        if (player == null) return 1.0;
        int maxAir = Math.max(1, player.getMaxAirSupply());
        return (double) Math.max(0, player.getAirSupply()) / maxAir;
    }

    public boolean isRecoveringAir() {
        return recoveringAir;
    }

    /**
     * التحقق من أن العمود فوق البوت مفتوح حتى الهواء بدون سقف جليدي أو جسر أو صخر يحجز الصعود.
     */
    public static boolean hasOpenWaterSurfaceAbove(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        for (int dy = 1; dy <= 140; dy++) {
            BlockPos check = pos.above(dy);
            if (FarmPathfinder.isWater(level, check)) {
                continue;
            }
            if (FarmPathfinder.isPassable(level, check) && FarmPathfinder.isPassable(level, check.above())) {
                return true;
            }
            return false;
        }
        return false;
    }

    /**
     * التحقق من خلو كامل عرض جسم البوت (وليس المركز فقط) من أي حافة أو سقف يمنع الصعود المباشر للسطح.
     */
    private static boolean hasClearColumnAroundBodyToSurface(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return false;
        double[] offsets = {-0.3, 0.3};
        for (double ox : offsets) {
            for (double oz : offsets) {
                BlockPos corner = BlockPos.containing(player.getX() + ox, player.getY(), player.getZ() + oz);
                if (!hasOpenWaterSurfaceAbove(level, corner)) {
                    return false;
                }
            }
        }
        return hasOpenWaterSurfaceAbove(level, player.blockPosition());
    }

    /**
     * الحفاظ على طفو البوت فوق سطح الماء أثناء الثبات أو الانتظار أو القتال ومنع الانحناء أو الغرق.
     */
    public static void maintainWaterBuoyancy(Minecraft client, LocalPlayer player, ClientLevel level, Entity focusEntity) {
        if (client == null || client.options == null || player == null || level == null) return;
        client.options.keyShift.setDown(false);
        if (!isEntityInWater(level, player)) {
            return;
        }

        boolean eyesInWater = isEyesInWater(level, player);
        double airRatio = getAirRatio(player);

        if (eyesInWater) {
            client.options.keySprint.setDown(false);
            player.setSprinting(false);
        }

        if (eyesInWater && airRatio <= 0.60) {
            client.options.keyJump.setDown(true);
            return;
        }

        if (focusEntity != null && focusEntity.getY() < player.getY() - 2.0 && airRatio > 0.75
                && hasOpenWaterSurfaceAbove(level, player.blockPosition())) {
            client.options.keyJump.setDown(false);
            return;
        }

        boolean deepWaterHere = FarmPathfinder.isWater(level, player.blockPosition().above());
        client.options.keyJump.setDown(eyesInWater || deepWaterHere || !player.onGround());
    }

    /**
     * حارس التنفس الطارئ: يبادر بالصعود للسطح عند انخفاض الأكسجين إلى <= 60%،
     * وإذا علق البوت تحت حافة أو سقف أو لم يرتفع خلال نصف ثانية يبحث فوراً عن أقرب مخرج هوائي عبر 3D BFS.
     */
    public boolean handleUrgentWaterBreathing(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode) {
        if (client == null || client.options == null || player == null || level == null) {
            recoveringAir = false;
            airEscapePath.clear();
            airRiseStuckTicks = 0;
            lastAirRecoveryY = Double.NaN;
            return false;
        }

        boolean inWater = isEntityInWater(level, player);
        boolean eyesInWater = isEyesInWater(level, player);
        double airRatio = getAirRatio(player);

        if (!inWater && !eyesInWater) {
            recoveringAir = false;
            airEscapePath.clear();
            airRiseStuckTicks = 0;
            lastAirRecoveryY = Double.NaN;
            return false;
        }

        if (eyesInWater && airRatio <= 0.60) {
            recoveringAir = true;
        } else if (!eyesInWater && airRatio >= 0.90) {
            recoveringAir = false;
            airEscapePath.clear();
            airRiseStuckTicks = 0;
            lastAirRecoveryY = Double.NaN;
        } else if (eyesInWater && airRatio >= 0.96) {
            // في حال استعاد الهواء في عمود فقاعات صاعد أو جيب هواء
            recoveringAir = false;
            airEscapePath.clear();
            airRiseStuckTicks = 0;
            lastAirRecoveryY = Double.NaN;
        }

        if (!recoveringAir) {
            return false;
        }

        // إيقاف أي عنصر مبطئ للحركة (درع أو طعام) ومنع الانحناء والركض الغاطس فوراً
        client.options.keyUse.setDown(false);
        if (player.isUsingItem()) {
            if (gameMode != null) {
                gameMode.releaseUsingItem(player);
            }
            player.stopUsingItem();
        }
        client.options.keyShift.setDown(false);
        client.options.keySprint.setDown(false);
        player.setSprinting(false);
        client.options.keyDown.setDown(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);

        if (!eyesInWater) {
            // الرأس بالفعل فوق الماء ويتنفس: نحافظ على الطفو في المكان حتى يمتلئ شريط الأكسجين بأمان
            airEscapePath.clear();
            airRiseStuckTicks = 0;
            lastAirRecoveryY = Double.NaN;
            client.options.keyUp.setDown(false);
            maintainWaterBuoyancy(client, player, level, null);
            return true;
        }

        // رصد تعثّر الصعود العمودي (مثلاً عند انحشار طرف الرأس تحت حافة ضفة أو جسر)
        if (Double.isNaN(lastAirRecoveryY) || player.getY() > lastAirRecoveryY + 0.15) {
            lastAirRecoveryY = player.getY();
            airRiseStuckTicks = 0;
        } else {
            airRiseStuckTicks++;
        }

        boolean clearAboveBody = hasClearColumnAroundBodyToSurface(level, player);
        if (clearAboveBody && airRiseStuckTicks < 12) {
            airEscapePath.clear();
            client.options.keyUp.setDown(false);
            client.options.keyJump.setDown(true);
            if (player.getXRot() > -20.0f) {
                player.setXRot(-35.0f);
            }
            return true;
        }

        // السقف مسدود أو طرف الجسم محصور تحت حافة: البحث عن أقرب جيب هواء أو مخرج للسطح عبر 3D BFS
        if (airEscapePath.isEmpty() || airEscapeRecalcCooldown <= 0) {
            List<BlockPos> found = findNearestAirPocketPath(level, player.blockPosition(), 16);
            airEscapePath.clear();
            if (!found.isEmpty()) {
                airEscapePath.addAll(found);
            }
            airEscapeRecalcCooldown = 8;
        }

        if (!airEscapePath.isEmpty()) {
            followAirEscapeStep(client, player, level);
            return true;
        }

        // احتياط إذا كان في مكان مغلق خارج نطاق 16 بلوكة: الصعود مع محاولة التحرك للخارج بدون انحناء أو سبرنت غاطس
        client.options.keyJump.setDown(true);
        client.options.keyUp.setDown(true);
        if (player.getXRot() > -15.0f) {
            player.setXRot(-30.0f);
        }
        return true;
    }

    private void followAirEscapeStep(Minecraft client, LocalPlayer player, ClientLevel level) {
        client.options.keyShift.setDown(false);
        client.options.keySprint.setDown(false);
        player.setSprinting(false);

        while (airEscapePath.size() > 1) {
            BlockPos n0 = airEscapePath.get(0);
            double dx0 = player.getX() - (n0.getX() + 0.5);
            double dz0 = player.getZ() - (n0.getZ() + 0.5);
            if (dx0 * dx0 + dz0 * dz0 < 0.55 && Math.abs(player.getY() - n0.getY()) < 0.85) {
                airEscapePath.remove(0);
            } else {
                break;
            }
        }

        if (airEscapePath.isEmpty()) {
            client.options.keyUp.setDown(false);
            client.options.keyJump.setDown(true);
            return;
        }

        BlockPos target = airEscapePath.get(0);
        double tx = target.getX() + 0.5;
        double ty = target.getY();
        double tz = target.getZ() + 0.5;
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        double horizSq = dx * dx + dz * dz;

        BotEquipmentHelper.smoothLookAt(player, tx, Math.max(player.getEyeY(), ty + 0.75), tz, 55.0f);

        boolean moveHoriz = horizSq > 0.04;
        client.options.keyUp.setDown(moveHoriz);

        double dy = ty - player.getY();
        if (dy > 0.15) {
            client.options.keyJump.setDown(true);
        } else if (dy < -0.5) {
            // لا نضغط Shift أبداً حتى لا يعلق منحنياً؛ يكفي تحرير القفز مؤقتاً للانخفاض تحت عائق
            client.options.keyJump.setDown(false);
        } else {
            boolean hasCeiling = !isCeilingClear(level, player.blockPosition());
            client.options.keyJump.setDown(!hasCeiling);
        }
    }

    /**
     * البحث بالعرض (3D BFS) عن أقرب خانة هواء صالحة للتنفس أو فتحة سطحية مفتوحة.
     */
    private static List<BlockPos> findNearestAirPocketPath(ClientLevel level, BlockPos start, int maxRadius) {
        if (level == null || start == null) return Collections.emptyList();

        Deque<BlockPos> queue = new ArrayDeque<>();
        Set<BlockPos> visited = new HashSet<>();
        Map<BlockPos, BlockPos> parent = new HashMap<>();

        queue.add(start);
        visited.add(start);

        Direction[] dirs = {
            Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN
        };

        BlockPos airGoal = null;
        BlockPos bestFallback = null;
        double bestFallbackScore = -Double.MAX_VALUE;

        int iterations = 0;
        while (!queue.isEmpty() && iterations < 700) {
            iterations++;
            BlockPos curr = queue.poll();

            if (!curr.equals(start)) {
                BlockPos head = curr.above();
                if (!FarmPathfinder.isWater(level, head)
                    && level.getFluidState(head).isEmpty()
                    && FarmPathfinder.isFeetPassable(level, curr)
                    && FarmPathfinder.isPassable(level, head)) {
                    airGoal = curr;
                    break;
                }

                double score = (curr.getY() - start.getY()) * 2.5
                    + Math.sqrt(curr.distSqr(start)) * 0.4;
                if (score > bestFallbackScore) {
                    bestFallbackScore = score;
                    bestFallback = curr;
                }
            }

            for (Direction dir : dirs) {
                BlockPos next = curr.relative(dir);
                if (visited.contains(next)) continue;

                int dx = Math.abs(next.getX() - start.getX());
                int dz = Math.abs(next.getZ() - start.getZ());
                int dy = next.getY() - start.getY();
                if (dx > maxRadius || dz > maxRadius || dy < -4 || dy > 14) {
                    continue;
                }

                if (FarmPathfinder.isWaterColumnHazardous(level, next)
                    || FarmPathfinder.isHazard(level.getBlockState(next))
                    || FarmPathfinder.isHazard(level.getBlockState(next.above()))
                    || !FarmPathfinder.isFeetPassable(level, next)
                    || !FarmPathfinder.isPassable(level, next.above())) {
                    continue;
                }

                // إذا لم تكن الخانة مائية، نتحقق من وجود أرضية صالحة تحتها قبل السماح بالمشي عليها
                if (!FarmPathfinder.isWater(level, next) && !FarmPathfinder.isWater(level, next.below())) {
                    if (!hasSafeLandingDepth(level, next, 3)) {
                        continue;
                    }
                }

                visited.add(next);
                parent.put(next, curr);
                queue.add(next);
            }
        }

        BlockPos target = airGoal != null ? airGoal : bestFallback;
        if (target == null || target.equals(start)) {
            return Collections.emptyList();
        }

        List<BlockPos> path = new ArrayList<>();
        BlockPos step = target;
        while (step != null && !step.equals(start)) {
            path.add(step);
            step = parent.get(step);
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * تحرير زر القفز على اليابسة، أو الحفاظ على الطفو المائي الآمن في المياه العميقة.
     */
    public static void releaseJumpOrMaintainWaterBuoyancy(Minecraft client, LocalPlayer player, ClientLevel level, Entity focusEntity) {
        if (client == null || client.options == null) return;
        if (player != null && level != null && isEntityInWater(level, player)) {
            maintainWaterBuoyancy(client, player, level, focusEntity);
        } else {
            client.options.keyJump.setDown(false);
        }
    }
}
