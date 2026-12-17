package com.helpermod.bot.boss;

import com.helpermod.bot.BotEquipmentHelper;
import com.helpermod.bot.path.BotNavigator;
import com.helpermod.bot.path.FarmPathfinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * حارس البقاء التكتيكي في بُعد The End:
 * - تفادي سحب Dragon Breath (AreaEffectCloud) والهروب الفوري خارج نطاقها.
 * - إنقاذ السقوط عبر Water Bucket MLG قبل الارتطام بالأرض والتقاط الماء بعد الهبوط.
 * - إنقاذ السقوط نحو الـ Void برمي Ender Pearl نحو مركز الجزيرة.
 */
public final class EndSurvivalGuard {

    private BlockPos mlgPlacedWaterPos = null;
    private int mlgPickupDelayTicks = 0;
    private int pearlEscapeCooldown = 0;

    public void reset() {
        mlgPlacedWaterPos = null;
        mlgPickupDelayTicks = 0;
        pearlEscapeCooldown = 0;
    }

    public void tickCooldowns() {
        if (mlgPickupDelayTicks > 0) mlgPickupDelayTicks--;
        if (pearlEscapeCooldown > 0) pearlEscapeCooldown--;
    }

    /**
     * تنفيذ حراسة السقوط والـ Void وتفادي سحب الحمض في كل Tick.
     *
     * @return true إذا تولى الحارس التحكم بالحركة في هذه التكة لإنقاذ البوت
     */
    public boolean tickSurvival(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            boolean waterClutchEnabled) {
        if (client == null || player == null || level == null || gameMode == null) {
            return false;
        }

        // 1. التقاط ماء الـ MLG بعد الهبوط الآمن
        if (mlgPlacedWaterPos != null) {
            if (!FarmPathfinder.isWater(level, mlgPlacedWaterPos)
                    || player.distanceToSqr(Vec3.atCenterOf(mlgPlacedWaterPos)) > 6.0 * 6.0) {
                mlgPlacedWaterPos = null;
                mlgPickupDelayTicks = 0;
            } else if (mlgPickupDelayTicks <= 0 && (player.onGround() || BotNavigator.isEntityInWater(level, player))) {
                if (tryPickupWater(client, player, gameMode, mlgPlacedWaterPos)) {
                    mlgPlacedWaterPos = null;
                    return true;
                }
            }
        }

        // 2. إنقاذ السقوط القاتل أو السقوط في الـ Void
        boolean inWater = BotNavigator.isEntityInWater(level, player);
        if (!player.onGround() && !inWater && player.getDeltaMovement().y < -0.35) {
            BlockPos groundBelow = findSolidGroundBelow(level, player.blockPosition(), 42);
            if (groundBelow == null) {
                // فوق الـ Void مباشرة: رمي Ender Pearl نحو مركز الجزيرة (0, 64, 0)
                if (pearlEscapeCooldown <= 0 && tryThrowPearlToCenter(client, player, gameMode)) {
                    pearlEscapeCooldown = 25;
                    return true;
                }
            } else if (waterClutchEnabled) {
                double distToGround = player.getY() - (groundBelow.getY() + 1.0);
                boolean dangerousFall = player.fallDistance >= 3.5 || player.getDeltaMovement().y < -0.62;
                if (dangerousFall && distToGround >= 0.8 && distToGround <= 4.5
                        && findItemSlot(player, Items.WATER_BUCKET) != -1) {
                    if (tryPlaceMlgWater(client, player, gameMode, groundBelow)) {
                        mlgPlacedWaterPos = groundBelow.above().immutable();
                        mlgPickupDelayTicks = 8;
                        return true;
                    }
                }
            }
        }

        // 3. تفادي سحب Dragon Breath (AreaEffectCloud)
        AreaEffectCloud dangerousCloud = findNearestDangerousCloud(level, player, 7.5);
        if (dangerousCloud != null) {
            evadeBreathCloud(client, player, level, dangerousCloud);
            return true;
        }

        return false;
    }

    public static boolean isPositionInBreathCloud(ClientLevel level, Vec3 pos) {
        if (level == null || pos == null) return false;
        AABB box = new AABB(pos.x - 6.0, pos.y - 2.0, pos.z - 6.0, pos.x + 6.0, pos.y + 3.0, pos.z + 6.0);
        for (AreaEffectCloud cloud : level.getEntitiesOfClass(AreaEffectCloud.class, box)) {
            if (!cloud.isAlive() || cloud.isRemoved()) continue;
            double r = Math.max(2.0, cloud.getRadius()) + 1.4;
            double dx = pos.x - cloud.getX();
            double dz = pos.z - cloud.getZ();
            if (dx * dx + dz * dz <= r * r && Math.abs(pos.y - cloud.getY()) <= 2.5) {
                return true;
            }
        }
        return false;
    }

    private static AreaEffectCloud findNearestDangerousCloud(ClientLevel level, LocalPlayer player, double scanRadius) {
        AABB box = player.getBoundingBox().inflate(scanRadius, 3.0, scanRadius);
        AreaEffectCloud closest = null;
        double closestDistSq = Double.MAX_VALUE;
        for (AreaEffectCloud cloud : level.getEntitiesOfClass(AreaEffectCloud.class, box)) {
            if (!cloud.isAlive() || cloud.isRemoved()) continue;
            double safeRadius = Math.max(2.0, cloud.getRadius()) + 1.6;
            double dx = player.getX() - cloud.getX();
            double dz = player.getZ() - cloud.getZ();
            double horizSq = dx * dx + dz * dz;
            if (horizSq <= safeRadius * safeRadius && Math.abs(player.getY() - cloud.getY()) <= 2.6) {
                if (horizSq < closestDistSq) {
                    closestDistSq = horizSq;
                    closest = cloud;
                }
            }
        }
        return closest;
    }

    private static void evadeBreathCloud(Minecraft client, LocalPlayer player, ClientLevel level, AreaEffectCloud cloud) {
        double dx = player.getX() - cloud.getX();
        double dz = player.getZ() - cloud.getZ();
        double len = Math.hypot(dx, dz);
        double dirX;
        double dirZ;
        if (len < 0.15) {
            // الاتجاه نحو مركز الجزيرة كخيار آمن
            double toCenterLen = Math.hypot(-player.getX(), -player.getZ());
            dirX = toCenterLen > 0.1 ? (-player.getX() / toCenterLen) : 1.0;
            dirZ = toCenterLen > 0.1 ? (-player.getZ() / toCenterLen) : 0.0;
        } else {
            dirX = dx / len;
            dirZ = dz / len;
        }

        // إذا كان الاتجاه يؤدي لحافة Void، نغيّر الزاوية نحو مركز الجزيرة
        if (BotNavigator.isHazardOrDropAhead(level, player, dirX, dirZ)) {
            double toCenterLen = Math.hypot(-player.getX(), -player.getZ());
            if (toCenterLen > 0.1) {
                dirX = -player.getX() / toCenterLen;
                dirZ = -player.getZ() / toCenterLen;
            }
        }

        float yaw = (float) (Math.atan2(dirZ, dirX) * 180.0 / Math.PI) - 90.0f;
        player.setYRot(yaw);
        player.yHeadRot = yaw;
        player.yBodyRot = yaw;
        player.setXRot(10.0f);

        boolean safeAhead = !BotNavigator.isHazardOrDropAhead(level, player, dirX, dirZ);
        boolean inWater = BotNavigator.isEntityInWater(level, player);
        client.options.keyShift.setDown(false);
        client.options.keyUp.setDown(safeAhead);
        client.options.keyDown.setDown(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);
        client.options.keySprint.setDown(safeAhead && !inWater);
        player.setSprinting(safeAhead && !inWater);
        BotNavigator.releaseJumpOrMaintainWaterBuoyancy(client, player, level, null);
    }

    private static BlockPos findSolidGroundBelow(ClientLevel level, BlockPos start, int maxDepth) {
        int minY = level.getMinY();
        for (int dy = 1; dy <= maxDepth; dy++) {
            BlockPos check = start.below(dy);
            if (check.getY() < minY) break;
            BlockState st = level.getBlockState(check);
            if (!st.isAir() && !FarmPathfinder.isHazard(st) && !st.getCollisionShape(level, check).isEmpty()) {
                return check;
            }
        }
        return null;
    }

    private static boolean tryPlaceMlgWater(
            Minecraft client,
            LocalPlayer player,
            MultiPlayerGameMode gameMode,
            BlockPos groundPos) {
        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, s -> !s.isEmpty() && s.is(Items.WATER_BUCKET) ? 1 : 0, 1, 6)) {
            return false;
        }
        double tx = groundPos.getX() + 0.5;
        double ty = groundPos.getY() + 1.0;
        double tz = groundPos.getZ() + 0.5;
        BotEquipmentHelper.smoothLookAt(player, tx, ty, tz, 180.0f);
        player.setXRot(89.0f);

        BlockHitResult hit = new BlockHitResult(new Vec3(tx, ty, tz), Direction.UP, groundPos, false);
        gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private static boolean tryPickupWater(
            Minecraft client,
            LocalPlayer player,
            MultiPlayerGameMode gameMode,
            BlockPos waterPos) {
        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, s -> !s.isEmpty() && s.is(Items.BUCKET) ? 1 : 0, 1, 6)) {
            return false;
        }
        BotEquipmentHelper.releaseMovementKeys(client);
        double tx = waterPos.getX() + 0.5;
        double ty = waterPos.getY() + 0.2;
        double tz = waterPos.getZ() + 0.5;
        BotEquipmentHelper.smoothLookAt(player, tx, ty, tz, 180.0f);
        player.setXRot(86.0f);

        BlockHitResult hit = new BlockHitResult(new Vec3(tx, ty, tz), Direction.UP, waterPos, false);
        gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private static boolean tryThrowPearlToCenter(
            Minecraft client,
            LocalPlayer player,
            MultiPlayerGameMode gameMode) {
        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, s -> !s.isEmpty() && s.is(Items.ENDER_PEARL) ? 1 : 0, 1, 5)) {
            return false;
        }
        double dx = -player.getX();
        double dz = -player.getZ();
        float yaw = (float) (Math.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        player.setYRot(yaw);
        player.yHeadRot = yaw;
        player.yBodyRot = yaw;
        player.setXRot(-35.0f);

        gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private static int findItemSlot(LocalPlayer player, Item item) {
        if (player == null || item == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item)) {
                return i;
            }
        }
        return -1;
    }
}
