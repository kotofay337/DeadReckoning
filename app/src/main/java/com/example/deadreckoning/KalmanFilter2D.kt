package com.example.deadreckoning

/**
 * 2D-фильтр Калмана для инерциальной навигации.
 * Состояние: [x, y, vx, vy, bx, by] (позиция, скорость, смещение нуля акселерометра).
 * Позволяет точно интегрировать ускорение и автоматически вычитать дрейф.
 */
class KalmanFilter2D {
    var x = DoubleArray(6)
    var P = Array(6) { DoubleArray(6) }

    init {
        for (i in 0 until 6) P[i][i] = 1.0
    }

    fun reset() {
        x.fill(0.0)
        for (i in 0 until 6) {
            for (j in 0 until 6) P[i][j] = 0.0
            P[i][i] = 10.0
        }
    }

    fun predict(aE: Double, aN: Double, dt: Double) {
        if (dt <= 0.0 || dt > 0.5) return
        
        val F = Array(6) { DoubleArray(6) }
        for (i in 0 until 6) F[i][i] = 1.0
        F[0][2] = dt
        F[1][3] = dt
        F[0][4] = -0.5 * dt * dt
        F[1][5] = -0.5 * dt * dt
        F[2][4] = -dt
        F[3][5] = -dt

        val u = doubleArrayOf(0.5 * dt * dt * aE, 0.5 * dt * dt * aN, dt * aE, dt * aN, 0.0, 0.0)

        val newX = DoubleArray(6)
        for (i in 0 until 6) {
            var sum = 0.0
            for (j in 0 until 6) sum += F[i][j] * x[j]
            newX[i] = sum + u[i]
        }
        x = newX

        val FP = Array(6) { DoubleArray(6) }
        for (i in 0 until 6) {
            for (j in 0 until 6) {
                var sum = 0.0
                for (k in 0 until 6) sum += F[i][k] * P[k][j]
                FP[i][j] = sum
            }
        }
        val FPFT = Array(6) { DoubleArray(6) }
        for (i in 0 until 6) {
            for (j in 0 until 6) {
                var sum = 0.0
                for (k in 0 until 6) sum += FP[i][k] * F[j][k]
                FPFT[i][j] = sum
            }
        }
        
        val q_pos = 1e-4
        val q_vel = 1e-2
        val q_bias = 1e-6
        for (i in 0 until 6) {
            for (j in 0 until 6) P[i][j] = FPFT[i][j]
        }
        P[0][0] += q_pos; P[1][1] += q_pos
        P[2][2] += q_vel; P[3][3] += q_vel
        P[4][4] += q_bias; P[5][5] += q_bias
    }

    fun updateGps(gpsE: Double, gpsN: Double, variance: Double) {
        val H = Array(2) { DoubleArray(6) }
        H[0][0] = 1.0
        H[1][1] = 1.0
        
        val z = doubleArrayOf(gpsE, gpsN)
        val R = Array(2) { DoubleArray(2) }
        R[0][0] = variance
        R[1][1] = variance
        
        update(z, H, R)
    }

    fun updateZupt() {
        val H = Array(2) { DoubleArray(6) }
        H[0][2] = 1.0
        H[1][3] = 1.0
        
        val z = doubleArrayOf(0.0, 0.0)
        val R = Array(2) { DoubleArray(2) }
        R[0][0] = 0.01
        R[1][1] = 0.01
        
        update(z, H, R)
    }

    private fun update(z: DoubleArray, H: Array<DoubleArray>, R: Array<DoubleArray>) {
        val dimZ = z.size
        
        val y = DoubleArray(dimZ)
        for (i in 0 until dimZ) {
            var sum = 0.0
            for (j in 0 until 6) sum += H[i][j] * x[j]
            y[i] = z[i] - sum
        }
        
        val HP = Array(dimZ) { DoubleArray(6) }
        for (i in 0 until dimZ) {
            for (j in 0 until 6) {
                var sum = 0.0
                for (k in 0 until 6) sum += H[i][k] * P[k][j]
                HP[i][j] = sum
            }
        }
        val S = Array(dimZ) { DoubleArray(dimZ) }
        for (i in 0 until dimZ) {
            for (j in 0 until dimZ) {
                var sum = 0.0
                for (k in 0 until 6) sum += HP[i][k] * H[j][k]
                S[i][j] = sum + R[i][j]
            }
        }
        
        val det = S[0][0] * S[1][1] - S[0][1] * S[1][0]
        if (Math.abs(det) < 1e-9) return
        val Sinv = Array(2) { DoubleArray(2) }
        Sinv[0][0] = S[1][1] / det
        Sinv[0][1] = -S[0][1] / det
        Sinv[1][0] = -S[1][0] / det
        Sinv[1][1] = S[0][0] / det
        
        val PHT = Array(6) { DoubleArray(dimZ) }
        for (i in 0 until 6) {
            for (j in 0 until dimZ) {
                var sum = 0.0
                for (k in 0 until 6) sum += P[i][k] * H[j][k]
                PHT[i][j] = sum
            }
        }
        
        val K = Array(6) { DoubleArray(dimZ) }
        for (i in 0 until 6) {
            for (j in 0 until dimZ) {
                var sum = 0.0
                for (k in 0 until dimZ) sum += PHT[i][k] * Sinv[k][j]
                K[i][j] = sum
            }
        }
        
        for (i in 0 until 6) {
            var sum = 0.0
            for (j in 0 until dimZ) sum += K[i][j] * y[j]
            x[i] += sum
        }
        
        val KH = Array(6) { DoubleArray(6) }
        for (i in 0 until 6) {
            for (j in 0 until 6) {
                var sum = 0.0
                for (k in 0 until dimZ) sum += K[i][k] * H[k][j]
                KH[i][j] = sum
            }
        }
        
        val newP = Array(6) { DoubleArray(6) }
        for (i in 0 until 6) {
            for (j in 0 until 6) {
                var sum = 0.0
                for (k in 0 until 6) sum += ((if (i == k) 1.0 else 0.0) - KH[i][k]) * P[k][j]
                newP[i][j] = sum
            }
        }
        P = newP
    }
}
